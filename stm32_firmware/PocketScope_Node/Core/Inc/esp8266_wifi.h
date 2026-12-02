/**
 * @file    esp8266_wifi.h
 * @brief   ESP8266 AT-command SoftAP / AP+STA Coexistence + TCP Server driver over USART6 (PC6/PC7)
 */

#ifndef ESP8266_WIFI_H
#define ESP8266_WIFI_H

#include "stm32f4xx_hal.h"
#include <stdint.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

/* SoftAP hotspot settings (always available at 192.168.4.1:8080) */
#define ESP8266_AP_SSID         "PocketScope_AP"
#define ESP8266_AP_PASS         "12345678"
#define ESP8266_TCP_PORT        8080u

/*
 * Optional STA router settings (AP + STA coexistence mode, CWMODE=3):
 *   - Keep ESP8266_STA_ENABLE = 1 and fill in your 2.4GHz Wi-Fi SSID & password below.
 *   - Leave ESP8266_STA_SSID as "" (or ESP8266_STA_ENABLE = 0) to run SoftAP-only.
 *   - Uses _CUR / AT+SYSSTORE=0 so credentials stay in RAM only (zero Flash residue).
 */
#define ESP8266_STA_ENABLE      1
/* UTF-8 bytes for "敬-不完美的明天" (avoids GBK/UTF-8 compiler encoding mismatch) */
#define ESP8266_STA_SSID        "\xE6\x95\xAC-\xE4\xB8\x8D\xE5\xAE\x8C\xE7\xBE\x8E\xE7\x9A\x84\xE6\x98\x8E\xE5\xA4\xA9"
#define ESP8266_STA_PASS        "y20060824"
#define ESP8266_STA_TIMEOUT_MS  18000u

typedef void (*esp8266_rx_byte_cb_t)(uint8_t byte);

/**
 * @brief Initialize driver handles and start interrupt-driven UART RX.
 */
void esp8266_init(UART_HandleTypeDef *esp_uart,
                  UART_HandleTypeDef *dbg_uart,
                  esp8266_rx_byte_cb_t rx_byte_cb);

/**
 * @brief Configure ESP8266 as SoftAP ("PocketScope_AP", 192.168.4.1:8080) and,
 *        when ESP8266_STA_SSID is non-empty, also join the 2.4GHz router (AP+STA coexist).
 * @return true if AT init and TCP server startup succeeded.
 */
bool esp8266_start_softap_server(void);

/**
 * @brief Drain RX ring buffer, handle CONNECT/CLOSED/+IPD binary streams.
 *        Must be called frequently from the communication task.
 */
void esp8266_poll(void);

/**
 * @brief Check whether ESP8266 AT initialization succeeded.
 */
bool esp8266_is_ready(void);

/**
 * @brief Check whether ESP8266 obtained a valid router STA IP in AP+STA mode.
 */
bool esp8266_has_sta_ip(void);

/**
 * @brief Return the STA IP string (e.g., "192.168.1.42") or "0.0.0.0" if not joined.
 */
const char *esp8266_get_sta_ip(void);

/**
 * @brief Check whether a TCP client (Android phone) is currently connected.
 */
bool esp8266_is_client_connected(void);

/**
 * @brief Send raw binary bytes to the active TCP client via AT+CIPSEND.
 */
bool esp8266_tcp_send(const uint8_t *data, uint16_t len);

/**
 * @brief Print formatted debug message to USART1 (DAP-Link virtual COM port).
 */
void esp8266_log(const char *fmt, ...);

/**
 * @brief Hook to be called from HAL_UART_RxCpltCallback().
 */
void esp8266_on_uart_rx_cplt(UART_HandleTypeDef *huart);

/**
 * @brief Hook to be called from HAL_UART_ErrorCallback().
 */
void esp8266_on_uart_error(UART_HandleTypeDef *huart);

#ifdef __cplusplus
}
#endif

#endif /* ESP8266_WIFI_H */
