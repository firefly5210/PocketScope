/**
 * @file    esp8266_wifi.c
 * @brief   ESP8266 AT-command SoftAP + TCP Server driver over USART6 (PC6/PC7)
 *
 * Uses a 1024-byte interrupt-driven RX ring buffer and a dual-mode parser
 * (AT text lines + raw binary +IPD payloads) so binary 0xAA 0x55 frames
 * containing 0x00 / 0x0D / 0x0A are never corrupted.
 */

#include "esp8266_wifi.h"
#include "cmsis_os.h"
#include <stdio.h>
#include <stdarg.h>
#include <stdlib.h>
#include <string.h>

#define ESP_RX_RING_SIZE        1024u
#define ESP_RX_RING_MASK        (ESP_RX_RING_SIZE - 1u)
#define ESP_LINE_BUF_SIZE       128u

static UART_HandleTypeDef *s_esp_uart = NULL;
static UART_HandleTypeDef *s_dbg_uart = NULL;
static esp8266_rx_byte_cb_t s_rx_cb = NULL;

/* Lock-free single-producer (ISR) / single-consumer (comm task) ring buffer */
static volatile uint8_t  s_rx_ring[ESP_RX_RING_SIZE];
static volatile uint16_t s_rx_head = 0;
static volatile uint16_t s_rx_tail = 0;
static uint8_t           s_rx_it_byte = 0;

/* Parser state */
static char     s_line[ESP_LINE_BUF_SIZE];
static uint16_t s_line_len = 0;
static uint16_t s_ipd_remaining = 0;

/* AT response flags */
static volatile bool s_flag_ok = false;
static volatile bool s_flag_err = false;
static volatile bool s_flag_prompt = false;
static volatile bool s_flag_send_ok = false;
static volatile bool s_flag_send_fail = false;

/* Link state */
static bool   s_ready = false;
static bool   s_log_at_rx = false;
static int8_t s_client_id = -1;
static uint8_t s_send_fail_streak = 0;
static volatile bool s_flag_busy = false;
static char   s_ap_ip[20]  = "192.168.4.1";
static char   s_sta_ip[20] = "0.0.0.0";

static void extract_quoted_ip(const char *line, char *out, size_t out_size)
{
    if (line == NULL || out == NULL || out_size < 2u) {
        return;
    }
    const char *q1 = strchr(line, '"');
    if (q1 == NULL) {
        return;
    }
    q1++;
    const char *q2 = strchr(q1, '"');
    if (q2 == NULL || q2 <= q1) {
        return;
    }
    size_t len = (size_t)(q2 - q1);
    if (len >= out_size) {
        len = out_size - 1u;
    }
    memcpy(out, q1, len);
    out[len] = '\0';
}

void esp8266_log(const char *fmt, ...)
{
    if (s_dbg_uart == NULL || fmt == NULL) {
        return;
    }
    char buf[160];
    va_list args;
    va_start(args, fmt);
    int n = vsnprintf(buf, sizeof(buf), fmt, args);
    va_end(args);
    if (n > 0) {
        uint16_t len = (n < (int)sizeof(buf)) ? (uint16_t)n : (uint16_t)(sizeof(buf) - 1u);
        HAL_UART_Transmit(s_dbg_uart, (uint8_t *)buf, len, 50);
    }
}

static bool rx_ring_pop(uint8_t *out_byte)
{
    uint16_t tail = s_rx_tail;
    if (tail == s_rx_head) {
        return false;
    }
    *out_byte = s_rx_ring[tail];
    s_rx_tail = (uint16_t)((tail + 1u) & ESP_RX_RING_MASK);
    return true;
}

static void handle_completed_line(const char *line)
{
    if (line[0] == '\0') {
        return;
    }

    if (s_log_at_rx) {
        esp8266_log("[AT<] %s\r\n", line);
    }

    if (strcmp(line, "OK") == 0) {
        s_flag_ok = true;
        return;
    }
    if (strcmp(line, "ERROR") == 0 || strcmp(line, "FAIL") == 0) {
        s_flag_err = true;
        return;
    }
    if (strcmp(line, "SEND OK") == 0) {
        s_flag_send_ok = true;
        return;
    }
    if (strcmp(line, "SEND FAIL") == 0) {
        s_flag_send_fail = true;
        return;
    }
    if (strncmp(line, "busy", 4) == 0) {
        s_flag_busy = true;
        return;
    }

    /* Detect unexpected ESP8266 brownout / WDT reboot while running */
    if (strcmp(line, "ready") == 0 || strstr(line, "rst cause") != NULL ||
        strstr(line, "wdt reset") != NULL || strstr(line, "Fatal exception") != NULL) {
        if (!s_log_at_rx) {
            esp8266_log("[ESP] UNSOLICITED: %s\r\n", line);
        }
        if (s_ready && strcmp(line, "ready") == 0) {
            esp8266_log("[ESP] WARN: Module rebooted unexpectedly, scheduling re-init\r\n");
            s_ready = false;
            s_client_id = -1;
        }
        return;
    }

    /* Parse AT+CIFSR IP replies: +CIFSR:APIP,"192.168.4.1" / +CIFSR:STAIP,"192.168.x.x" */
    if (strncmp(line, "+CIFSR:APIP,", 12) == 0) {
        extract_quoted_ip(line + 12, s_ap_ip, sizeof(s_ap_ip));
        return;
    }
    if (strncmp(line, "+CIFSR:STAIP,", 13) == 0) {
        extract_quoted_ip(line + 13, s_sta_ip, sizeof(s_sta_ip));
        return;
    }
    if (strcmp(line, "WIFI GOT IP") == 0) {
        esp8266_log("[ESP] Router DHCP GOT IP\r\n");
        return;
    }
    if (strcmp(line, "WIFI DISCONNECT") == 0) {
        strcpy(s_sta_ip, "0.0.0.0");
        esp8266_log("[ESP] Router Wi-Fi disconnected\r\n");
        return;
    }

    /* Connection events: "0,CONNECT" / "0,CLOSED" */
    if (line[0] >= '0' && line[0] <= '4' && line[1] == ',') {
        int8_t id = (int8_t)(line[0] - '0');
        if (strcmp(&line[2], "CONNECT") == 0) {
            s_client_id = id;
            s_send_fail_streak = 0;
            esp8266_log("[ESP] Client %d CONNECTED\r\n", (int)id);
            return;
        }
        if (strcmp(&line[2], "CLOSED") == 0) {
            if (s_client_id == id) {
                s_client_id = -1;
            }
            esp8266_log("[ESP] Client %d CLOSED\r\n", (int)id);
            return;
        }
    }
}

void esp8266_poll(void)
{
    uint8_t b = 0;
    while (rx_ring_pop(&b)) {
        /* Mode 1: Raw binary +IPD payload bytes */
        if (s_ipd_remaining > 0u) {
            s_ipd_remaining--;
            if (s_rx_cb != NULL) {
                s_rx_cb(b);
            }
            continue;
        }

        /* Mode 2: AT text / prompt / +IPD header detection */
        if (b == '>') {
            s_flag_prompt = true;
            s_line_len = 0;
            continue;
        }

        if (b == '\r' || b == '\n') {
            if (s_line_len > 0u) {
                s_line[s_line_len] = '\0';
                handle_completed_line(s_line);
                s_line_len = 0;
            }
            continue;
        }

        if (s_line_len < (ESP_LINE_BUF_SIZE - 1u)) {
            s_line[s_line_len++] = (char)b;
            s_line[s_line_len] = '\0';
        } else {
            /* Line overflow guard */
            s_line_len = 0;
            continue;
        }

        /* Detect "+IPD,<id>,<len>:" immediately on ':' (no newline precedes binary payload) */
        if (b == ':') {
            char *ipd = strstr(s_line, "+IPD,");
            if (ipd != NULL) {
                int link_id = 0;
                int data_len = 0;
                if (sscanf(ipd, "+IPD,%d,%d:", &link_id, &data_len) == 2 && data_len > 0) {
                    if (link_id >= 0 && link_id <= 4) {
                        s_client_id = (int8_t)link_id;
                    }
                    s_ipd_remaining = (uint16_t)data_len;
                    s_line_len = 0;
                }
            }
        }
    }
}

static bool esp8266_send_at(const char *cmd, uint32_t timeout_ms)
{
    if (s_esp_uart == NULL || cmd == NULL) {
        return false;
    }

    esp8266_poll();
    s_flag_ok = false;
    s_flag_err = false;

    uint16_t len = (uint16_t)strlen(cmd);
    HAL_UART_Transmit(s_esp_uart, (uint8_t *)cmd, len, 100);
    HAL_UART_Transmit(s_esp_uart, (uint8_t *)"\r\n", 2, 50);

    uint32_t start = HAL_GetTick();
    while ((HAL_GetTick() - start) < timeout_ms) {
        esp8266_poll();
        if (s_flag_ok) {
            return true;
        }
        if (s_flag_err) {
            return false;
        }
        osDelay(5);
    }
    return false;
}

void esp8266_init(UART_HandleTypeDef *esp_uart,
                  UART_HandleTypeDef *dbg_uart,
                  esp8266_rx_byte_cb_t rx_byte_cb)
{
    s_esp_uart = esp_uart;
    s_dbg_uart = dbg_uart;
    s_rx_cb = rx_byte_cb;

    s_rx_head = 0;
    s_rx_tail = 0;
    s_line_len = 0;
    s_ipd_remaining = 0;
    s_ready = false;
    s_client_id = -1;
    s_send_fail_streak = 0;

    if (s_esp_uart != NULL) {
        __HAL_UART_CLEAR_OREFLAG(s_esp_uart);
        HAL_UART_Receive_IT(s_esp_uart, &s_rx_it_byte, 1);
    }
}

bool esp8266_start_softap_server(void)
{
    if (s_esp_uart == NULL) {
        return false;
    }

    s_ready = false;
    s_client_id = -1;
    s_log_at_rx = true;
    strcpy(s_ap_ip, "192.168.4.1");
    strcpy(s_sta_ip, "0.0.0.0");

    const bool sta_wanted = (ESP8266_STA_ENABLE != 0) && (ESP8266_STA_SSID[0] != '\0');
    esp8266_log("[ESP] Initializing ESP8266 (%s)...\r\n",
                sta_wanted ? "AP+STA coexist" : "SoftAP-only");

    /* Exit transparent mode if ESP8266 was left in it previously */
    HAL_UART_Transmit(s_esp_uart, (uint8_t *)"+++", 3, 50);
    osDelay(120);
    esp8266_poll();

    /* 1. Probe AT handshake */
    bool alive = false;
    for (int i = 0; i < 5; i++) {
        if (esp8266_send_at("AT", 400)) {
            alive = true;
            break;
        }
        osDelay(200);
    }
    if (!alive) {
        s_log_at_rx = false;
        esp8266_log("[ESP] ERROR: No response to AT on USART6 (PC6/PC7)\r\n");
        return false;
    }

    /* 2. Clean software reset so no stale STA/DHCP/RF state survives across MCU resets */
    if (esp8266_send_at("AT+RST", 800)) {
        osDelay(1600);
        esp8266_poll();
        for (int i = 0; i < 5; i++) {
            if (esp8266_send_at("AT", 400)) {
                break;
            }
            osDelay(200);
        }
    }

    /* 3. Disable echo, disable flash auto-save on v2.x, disable sleep, moderate RF TX power */
    (void)esp8266_send_at("ATE0", 500);
    (void)esp8266_send_at("AT+GMR", 500);
    (void)esp8266_send_at("AT+SYSSTORE=0", 400);
    (void)esp8266_send_at("AT+SLEEP=0", 400);
    (void)esp8266_send_at("AT+RFPOWER=52", 400);

    /* 4. Set Wi-Fi mode using _CUR first so config stays in RAM only (zero Flash residue) */
    bool use_cur = false;
    char cmd_buf[128];

    if (sta_wanted) {
        /* Join router in pure STA mode first to avoid SoftAP channel-hopping during WPA2 4-way handshake */
        use_cur = esp8266_send_at("AT+CWMODE_CUR=1", 1000);
        if (!use_cur) {
            (void)esp8266_send_at("AT+CWMODE=1", 1000);
        }
        (void)esp8266_send_at(use_cur ? "AT+CWDHCP_CUR=1,1" : "AT+CWDHCP=1,1", 800);

        esp8266_log("[ESP] Joining 2.4GHz router \"%s\"...\r\n", ESP8266_STA_SSID);
        snprintf(cmd_buf, sizeof(cmd_buf),
                 use_cur ? "AT+CWJAP_CUR=\"%s\",\"%s\"" : "AT+CWJAP=\"%s\",\"%s\"",
                 ESP8266_STA_SSID, ESP8266_STA_PASS);
        if (!esp8266_send_at(cmd_buf, ESP8266_STA_TIMEOUT_MS)) {
            esp8266_log("[ESP] WARN: Router join failed; draining and falling back to SoftAP\r\n");
            osDelay(500);
            esp8266_poll();
        }

        /* Now switch to AP+STA coexistence mode (keeps STA link alive + brings up PocketScope_AP) */
        if (!esp8266_send_at(use_cur ? "AT+CWMODE_CUR=3" : "AT+CWMODE=3", 1000)) {
            esp8266_log("[ESP] WARN: CWMODE=3 failed\r\n");
        }
        (void)esp8266_send_at(use_cur ? "AT+CWDHCP_CUR=2,1" : "AT+CWDHCP=2,1", 800);
    } else {
        use_cur = esp8266_send_at("AT+CWMODE_CUR=2", 1000);
        if (!use_cur) {
            if (!esp8266_send_at("AT+CWMODE=2", 1000)) {
                esp8266_log("[ESP] WARN: AT+CWMODE=2 failed\r\n");
            }
        }
        /* Explicitly ensure SoftAP DHCP server is enabled */
        (void)esp8266_send_at(use_cur ? "AT+CWDHCP_CUR=0,1" : "AT+CWDHCP=0,1", 800);
    }

    /* 5. Configure SoftAP on clean non-overlapping Channel 6, WPA2_PSK, up to 4 stations */
    snprintf(cmd_buf, sizeof(cmd_buf),
             use_cur ? "AT+CWSAP_CUR=\"%s\",\"%s\",6,3,4,0" : "AT+CWSAP=\"%s\",\"%s\",6,3,4,0",
             ESP8266_AP_SSID, ESP8266_AP_PASS);
    if (!esp8266_send_at(cmd_buf, 2500)) {
        snprintf(cmd_buf, sizeof(cmd_buf),
                 use_cur ? "AT+CWSAP_CUR=\"%s\",\"%s\",6,3" : "AT+CWSAP=\"%s\",\"%s\",6,3",
                 ESP8266_AP_SSID, ESP8266_AP_PASS);
        if (!esp8266_send_at(cmd_buf, 2500)) {
            esp8266_log("[ESP] WARN: SoftAP WPA2 config failed, trying open AP\r\n");
            snprintf(cmd_buf, sizeof(cmd_buf),
                     use_cur ? "AT+CWSAP_CUR=\"%s\",\"\",6,0" : "AT+CWSAP=\"%s\",\"\",6,0",
                     ESP8266_AP_SSID);
            (void)esp8266_send_at(cmd_buf, 2000);
        }
    }

    /* 6. Query assigned SoftAP & STA IP addresses */
    (void)esp8266_send_at("AT+CIFSR", 1500);

    /* 7. Enable multi-connection mode (retry once after draining in case ESP was busy) */
    bool mux_ok = false;
    for (int i = 0; i < 3; i++) {
        if (esp8266_send_at("AT+CIPMUX=1", 1000)) {
            mux_ok = true;
            break;
        }
        osDelay(300);
        esp8266_poll();
    }
    if (!mux_ok) {
        s_log_at_rx = false;
        esp8266_log("[ESP] ERROR: AT+CIPMUX=1 failed\r\n");
        return false;
    }

    /* 8. Close any stale server and open TCP server on port 8080 (listens on both AP & STA IPs) */
    (void)esp8266_send_at("AT+CIPSERVER=0", 500);
    osDelay(50);

    snprintf(cmd_buf, sizeof(cmd_buf), "AT+CIPSERVER=1,%u", (unsigned)ESP8266_TCP_PORT);
    if (!esp8266_send_at(cmd_buf, 1500)) {
        s_log_at_rx = false;
        esp8266_log("[ESP] ERROR: %s failed\r\n", cmd_buf);
        return false;
    }

    /* 9. Keep TCP connection open up to 300 seconds when idle */
    (void)esp8266_send_at("AT+CIPSTO=300", 800);

    s_log_at_rx = false;
    s_ready = true;
    esp8266_log("[ESP] SoftAP READY: SSID=%s PASS=%s TCP=%s:%u\r\n",
                ESP8266_AP_SSID, ESP8266_AP_PASS, s_ap_ip, (unsigned)ESP8266_TCP_PORT);
    if (esp8266_has_sta_ip()) {
        esp8266_log("[ESP] STA READY (Coexist): SSID=%s TCP=%s:%u\r\n",
                    ESP8266_STA_SSID, s_sta_ip, (unsigned)ESP8266_TCP_PORT);
    } else if (sta_wanted) {
        esp8266_log("[ESP] STA offline -> fallback to SoftAP %s:%u\r\n",
                    s_ap_ip, (unsigned)ESP8266_TCP_PORT);
    } else {
        esp8266_log("[ESP] STA disabled (set ESP8266_STA_SSID in esp8266_wifi.h to join router)\r\n");
    }
    return true;
}

bool esp8266_is_ready(void)
{
    return s_ready;
}

bool esp8266_has_sta_ip(void)
{
    return (s_sta_ip[0] != '\0' && strcmp(s_sta_ip, "0.0.0.0") != 0);
}

const char *esp8266_get_sta_ip(void)
{
    return s_sta_ip;
}

bool esp8266_is_client_connected(void)
{
    return (s_ready && s_client_id >= 0);
}

bool esp8266_tcp_send(const uint8_t *data, uint16_t len)
{
    if (!s_ready || s_client_id < 0 || data == NULL || len == 0u || s_esp_uart == NULL) {
        return false;
    }

    esp8266_poll();
    if (s_client_id < 0) {
        return false;
    }

    s_flag_prompt = false;
    s_flag_err = false;
    s_flag_send_ok = false;
    s_flag_send_fail = false;
    s_flag_busy = false;

    const char *fail_reason = "unknown";
    char cmd[32];
    int cmd_len = snprintf(cmd, sizeof(cmd), "AT+CIPSEND=%d,%u\r\n",
                           (int)s_client_id, (unsigned)len);
    HAL_UART_Transmit(s_esp_uart, (uint8_t *)cmd, (uint16_t)cmd_len, 50);

    /* Wait for '>' prompt (350 ms covers ESP8266 processing + incoming +IPD frames) */
    uint32_t start = HAL_GetTick();
    while ((HAL_GetTick() - start) < 350u) {
        esp8266_poll();
        if (s_flag_prompt) {
            break;
        }
        if (s_flag_busy) {
            /* Module is busy with previous TX/RX: back off briefly without killing link */
            osDelay(80);
            esp8266_poll();
            return false;
        }
        if (s_flag_err || s_client_id < 0) {
            fail_reason = (s_client_id < 0) ? "closed" : "prompt_err";
            goto send_failed;
        }
        osDelay(1);
    }
    if (!s_flag_prompt) {
        fail_reason = "prompt_timeout";
        goto send_failed;
    }

    /* Transmit raw binary frame burst */
    HAL_UART_Transmit(s_esp_uart, (uint8_t *)data, len, 100);

    /* Wait for SEND OK (800 ms covers Android Wi-Fi DTIM power-save ACK latency) */
    start = HAL_GetTick();
    while ((HAL_GetTick() - start) < 800u) {
        esp8266_poll();
        if (s_flag_send_ok) {
            s_send_fail_streak = 0;
            return true;
        }
        if (s_flag_send_fail || s_flag_err || s_client_id < 0) {
            fail_reason = s_flag_send_fail ? "send_fail" : ((s_client_id < 0) ? "closed" : "send_err");
            goto send_failed;
        }
        osDelay(1);
    }
    fail_reason = "send_ok_timeout";

send_failed:
    if (s_client_id < 0) {
        s_send_fail_streak = 0;
        return false;
    }
    s_send_fail_streak++;
    if (s_send_fail_streak == 1u || s_send_fail_streak == 5u || s_send_fail_streak >= 15u) {
        esp8266_log("[ESP] TX fail #%u (%s)\r\n", (unsigned)s_send_fail_streak, fail_reason);
    }
    if (s_send_fail_streak >= 15u) {
        esp8266_log("[ESP] Send streak failed, marking client disconnected\r\n");
        s_client_id = -1;
        s_send_fail_streak = 0;
    } else {
        osDelay(40);
        esp8266_poll();
    }
    return false;
}

void esp8266_on_uart_rx_cplt(UART_HandleTypeDef *huart)
{
    if (s_esp_uart == NULL || huart->Instance != s_esp_uart->Instance) {
        return;
    }

    uint16_t next_head = (uint16_t)((s_rx_head + 1u) & ESP_RX_RING_MASK);
    if (next_head != s_rx_tail) {
        s_rx_ring[s_rx_head] = s_rx_it_byte;
        s_rx_head = next_head;
    }
    HAL_UART_Receive_IT(s_esp_uart, &s_rx_it_byte, 1);
}

void esp8266_on_uart_error(UART_HandleTypeDef *huart)
{
    if (s_esp_uart == NULL || huart->Instance != s_esp_uart->Instance) {
        return;
    }

    __HAL_UART_CLEAR_OREFLAG(huart);
    __HAL_UART_CLEAR_FEFLAG(huart);
    __HAL_UART_CLEAR_NEFLAG(huart);
    __HAL_UART_CLEAR_PEFLAG(huart);
    HAL_UART_Receive_IT(s_esp_uart, &s_rx_it_byte, 1);
}
