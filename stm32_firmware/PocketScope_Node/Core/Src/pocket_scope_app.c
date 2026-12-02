/**
 * @file    pocket_scope_app.c
 * @brief   PocketScope HX32F4 FreeRTOS application implementation
 *
 * Hardware mapping (HX32F4 / STM32F407VET6):
 *   - USART6 (PC6/PC7, 115200): ESP8266 Wi-Fi SoftAP + TCP Server (192.168.4.1:8080)
 *   - USART1 (PA9/PA10, 115200): DAP-Link debug serial log
 *   - ADC1_IN1 (PA1): On-board pre-amplified microphone
 *   - PE8..PE15: 8 on-board active-LOW LEDs (remote controllable)
 *   - PB4 (TIM3_CH1): Passive buzzer PWM (remote frequency control)
 *   - TIM2: 100 Hz hardware sampling timer
 */

#include "pocket_scope_app.h"
#include "pocket_scope_proto.h"
#include "esp8266_wifi.h"

#include "adc.h"
#include "tim.h"
#include "usart.h"
#include "gpio.h"

#include "FreeRTOS.h"
#include "task.h"
#include "cmsis_os.h"

#include <math.h>
#include <stdbool.h>

#define SAMPLE_RING_SIZE        64u
#define SAMPLE_RING_MASK        (SAMPLE_RING_SIZE - 1u)
#define TX_BATCH_MIN_SAMPLES    10u  /* 10 samples @ 100Hz = 10 TCP bursts/sec (90B/burst) */
#define TX_BATCH_MAX_SAMPLES    15u  /* 15 * 9B = 135B max per AT+CIPSEND */

#ifndef M_PI
#define M_PI 3.14159265358979323846f
#endif

typedef struct {
    int16_t ch0;
    int16_t ch1;
} sample_pair_t;

/* Lock-free single-producer (sampleTask) / single-consumer (commTask) sample queue */
static volatile sample_pair_t s_sample_ring[SAMPLE_RING_SIZE];
static volatile uint16_t      s_sample_head = 0;
static volatile uint16_t      s_sample_tail = 0;

/* FreeRTOS sample task handle */
static TaskHandle_t s_sample_task_handle = NULL;

/* Protocol parser for incoming Android commands */
static ps_parser_t s_proto_parser;

/* Runtime controllable parameters */
static volatile uint8_t  s_signal_mode    = 1u;   /* Default: 1 = Dual-tone test wave (0=Mic ADC, 2=Square) */
static volatile uint8_t  s_sample_div     = 1u;   /* 1 = 100 Hz */
static volatile bool     s_stream_enabled = true;
static volatile bool     s_led_manual     = false;
static volatile uint8_t  s_led_mask       = 0x00u;

/* Signal generator & ADC state */
static uint32_t s_sample_tick = 0;
static uint32_t s_div_counter = 0;
static uint32_t s_lfsr_state  = 0xACE1u;
static int32_t  s_mic_dc_x256 = (2048 << 8);

/* -------------------------------------------------------------------------- */
/* Hardware Actuators                                                         */
/* -------------------------------------------------------------------------- */

static void apply_led_mask(uint8_t mask)
{
    /* HX32F4 PE8..PE15 LEDs are active-LOW: Reset = ON, Set = OFF */
    for (uint8_t i = 0; i < 8u; i++) {
        uint16_t pin = (uint16_t)(GPIO_PIN_8 << i);
        GPIO_PinState state = ((mask & (1u << i)) != 0u) ? GPIO_PIN_RESET : GPIO_PIN_SET;
        HAL_GPIO_WritePin(GPIOE, pin, state);
    }
}

static void apply_buzzer_freq(int16_t freq_hz)
{
    if (freq_hz <= 0) {
        __HAL_TIM_SET_COMPARE(&htim3, TIM_CHANNEL_1, 0u);
        return;
    }

    uint32_t f = (uint32_t)freq_hz;
    if (f < 200u) {
        f = 200u;
    } else if (f > 4000u) {
        f = 4000u;
    }

    /* TIM3 counter clock = 84 MHz / (83 + 1) = 1 MHz */
    uint32_t arr = (1000000u / f) - 1u;
    __HAL_TIM_SET_AUTORELOAD(&htim3, arr);
    __HAL_TIM_SET_COMPARE(&htim3, TIM_CHANNEL_1, arr / 2u);
    if (__HAL_TIM_GET_COUNTER(&htim3) > arr) {
        __HAL_TIM_SET_COUNTER(&htim3, 0u);
    }
}

static void handle_control_frame(const ps_frame_t *frame)
{
    uint16_t param_id = 0;
    int16_t value = 0;
    if (!ps_decode_param_cmd(frame, &param_id, &value)) {
        return;
    }

    switch (param_id) {
        case PS_PARAM_LED_MASK:
            if (value < 0) {
                s_led_manual = false;
                esp8266_log("[CMD] LED -> AUTO heartbeat\r\n");
            } else {
                s_led_manual = true;
                s_led_mask = (uint8_t)(value & 0xFF);
                apply_led_mask(s_led_mask);
                esp8266_log("[CMD] LED mask -> 0x%02X\r\n", (unsigned)s_led_mask);
            }
            break;

        case PS_PARAM_BUZZER_FREQ:
            apply_buzzer_freq(value);
            esp8266_log("[CMD] Buzzer -> %d Hz\r\n", (int)value);
            break;

        case PS_PARAM_SIGNAL_MODE:
            if (value >= 0 && value <= 2) {
                s_signal_mode = (uint8_t)value;
                esp8266_log("[CMD] Signal mode -> %d\r\n", (int)value);
            }
            break;

        case PS_PARAM_SAMPLE_DIV:
            if (value >= 1 && value <= 10) {
                s_sample_div = (uint8_t)value;
                esp8266_log("[CMD] Sample div -> %d (%d Hz)\r\n", (int)value, (int)(100 / value));
            }
            break;

        case PS_PARAM_STREAM_EN:
            s_stream_enabled = (value != 0);
            esp8266_log("[CMD] Stream -> %s\r\n", s_stream_enabled ? "ON" : "OFF");
            break;

        default:
            esp8266_log("[CMD] Unknown param 0x%04X = %d\r\n", (unsigned)param_id, (int)value);
            break;
    }
}

static void on_esp_rx_byte(uint8_t byte)
{
    ps_frame_t frame;
    if (ps_parser_feed_byte(&s_proto_parser, byte, &frame)) {
        if (frame.cmd == PS_CMD_CONTROL_PARAM) {
            handle_control_frame(&frame);
        }
    }
}

/* -------------------------------------------------------------------------- */
/* Sample Ring Buffer & 100 Hz Sampling Task                                  */
/* -------------------------------------------------------------------------- */

static uint16_t sample_ring_count(void)
{
    return (uint16_t)((s_sample_head - s_sample_tail) & SAMPLE_RING_MASK);
}

static void sample_ring_push(int16_t ch0, int16_t ch1)
{
    uint16_t next_head = (uint16_t)((s_sample_head + 1u) & SAMPLE_RING_MASK);
    if (next_head == s_sample_tail) {
        /* Overwrite oldest sample if full */
        s_sample_tail = (uint16_t)((s_sample_tail + 1u) & SAMPLE_RING_MASK);
    }
    s_sample_ring[s_sample_head].ch0 = ch0;
    s_sample_ring[s_sample_head].ch1 = ch1;
    s_sample_head = next_head;
}

static bool sample_ring_pop(sample_pair_t *out_pair)
{
    uint16_t tail = s_sample_tail;
    if (tail == s_sample_head) {
        return false;
    }
    out_pair->ch0 = s_sample_ring[tail].ch0;
    out_pair->ch1 = s_sample_ring[tail].ch1;
    s_sample_tail = (uint16_t)((tail + 1u) & SAMPLE_RING_MASK);
    return true;
}

static int16_t next_noise_small(int16_t amplitude)
{
    /* 16-bit Galois LFSR pseudo-random noise in [-amplitude, +amplitude] */
    uint32_t lsb = s_lfsr_state & 1u;
    s_lfsr_state >>= 1;
    if (lsb != 0u) {
        s_lfsr_state ^= 0xB400u;
    }
    int32_t centered = (int32_t)(s_lfsr_state & 0xFFu) - 128;
    return (int16_t)((centered * amplitude) / 128);
}

static uint16_t read_adc1_mic(void)
{
    uint16_t val = 2048u;
    if (HAL_ADC_Start(&hadc1) == HAL_OK) {
        if (HAL_ADC_PollForConversion(&hadc1, 2u) == HAL_OK) {
            val = (uint16_t)HAL_ADC_GetValue(&hadc1);
        }
        HAL_ADC_Stop(&hadc1);
    }
    return val;
}

static int16_t clamp_i16(int32_t v)
{
    if (v > 32767) return 32767;
    if (v < -32768) return -32768;
    return (int16_t)v;
}

static void vSampleTask(void *argument)
{
    (void)argument;
    for (;;) {
        /* Wait for 100 Hz hardware trigger from TIM2 ISR */
        ulTaskNotifyTake(pdTRUE, portMAX_DELAY);

        s_div_counter++;
        uint8_t div = s_sample_div;
        if (div == 0u) {
            div = 1u;
        }
        if ((s_div_counter % div) != 0u) {
            continue;
        }

        uint16_t adc_raw = read_adc1_mic();
        /* Slowly track DC bias (~0.6s time constant) so Mic signal centers around 0 */
        s_mic_dc_x256 += (((int32_t)adc_raw << 8) - s_mic_dc_x256) >> 6;
        int32_t mic_ac = ((int32_t)adc_raw - (s_mic_dc_x256 >> 8)) * 4;

        float t = (float)s_sample_tick * 0.01f * (float)div;
        s_sample_tick++;

        int16_t ch0 = 0;
        switch (s_signal_mode) {
            case 0u:
                /* Real hardware PA1 microphone AC signal */
                ch0 = clamp_i16(mic_ac);
                break;

            case 2u: {
                /* 2 Hz Square wave + slight noise (great for LPF & FFT odd harmonics) */
                float phase = fmodf(t * 2.0f, 1.0f);
                int32_t sq = (phase < 0.5f) ? 1100 : -1100;
                ch0 = clamp_i16(sq + next_noise_small(90));
                break;
            }

            case 1u:
            default: {
                /* 3.5 Hz main sine + 22 Hz high-frequency interference + noise */
                float s1 = 950.0f * sinf(2.0f * M_PI * 3.5f * t);
                float s2 = 380.0f * sinf(2.0f * M_PI * 22.0f * t);
                ch0 = clamp_i16((int32_t)(s1 + s2) + next_noise_small(85));
                break;
            }
        }

        sample_ring_push(ch0, (int16_t)adc_raw);
    }
}

/* -------------------------------------------------------------------------- */
/* Public Lifecycle & Communication Task                                      */
/* -------------------------------------------------------------------------- */

void pocket_scope_app_init(void)
{
    ps_parser_init(&s_proto_parser);

    /* Ensure all 8 active-LOW LEDs start OFF and buzzer starts silent */
    apply_led_mask(0x00u);
    apply_buzzer_freq(0);

    xTaskCreate(vSampleTask,
                "sampleTask",
                256u,
                NULL,
                (UBaseType_t)(tskIDLE_PRIORITY + 4u),
                &s_sample_task_handle);
}

void pocket_scope_on_tim2_elapsed(void)
{
    if (s_sample_task_handle != NULL) {
        BaseType_t woken = pdFALSE;
        vTaskNotifyGiveFromISR(s_sample_task_handle, &woken);
        portYIELD_FROM_ISR(woken);
    }
}

void pocket_scope_comm_task_run(void)
{
    /* Start PWM channel (CCR1=0 -> silent) and 100 Hz TIM2 interrupt */
    HAL_TIM_PWM_Start(&htim3, TIM_CHANNEL_1);
    __HAL_TIM_SET_COMPARE(&htim3, TIM_CHANNEL_1, 0u);
    HAL_TIM_Base_Start_IT(&htim2);

    esp8266_init(&huart6, &huart1, on_esp_rx_byte);
    esp8266_log("\r\n=== PocketScope HX32F4 Node Boot ===\r\n");

    /* Give ESP8266 module time to finish power-on boot */
    osDelay(800);

    uint32_t last_retry_tick = 0;
    uint32_t last_blink_tick = 0;
    bool     blink_phase     = false;

    (void)esp8266_start_softap_server();
    last_retry_tick = HAL_GetTick();

    uint8_t tx_burst_buf[TX_BATCH_MAX_SAMPLES * 12u];

    for (;;) {
        esp8266_poll();

        uint32_t now = HAL_GetTick();

        /* Retry ESP8266 init every 3 seconds if module wasn't ready */
        if (!esp8266_is_ready() && (now - last_retry_tick) >= 3000u) {
            last_retry_tick = now;
            (void)esp8266_start_softap_server();
        }

        /* Auto status heartbeat on PE8 / PE9 unless user manually controls LEDs */
        if (!s_led_manual) {
            uint32_t period = esp8266_is_client_connected() ? 200u : 500u;
            if ((now - last_blink_tick) >= period) {
                last_blink_tick = now;
                blink_phase = !blink_phase;
                uint8_t auto_mask = 0x00u;
                if (esp8266_is_client_connected()) {
                    auto_mask = blink_phase ? 0x03u : 0x01u; /* PE8 solid, PE9 activity blink */
                } else if (esp8266_is_ready()) {
                    auto_mask = blink_phase ? 0x01u : 0x00u; /* PE8 slow blink = AP ready */
                } else {
                    auto_mask = blink_phase ? 0x80u : 0x00u; /* PE15 blink = waiting for ESP8266 */
                }
                apply_led_mask(auto_mask);
            }
        }

        /* Stream batched binary frames when phone TCP client is connected */
        if (esp8266_is_client_connected() && s_stream_enabled) {
            uint16_t avail = sample_ring_count();
            if (avail >= TX_BATCH_MIN_SAMPLES) {
                uint16_t to_send = (avail > TX_BATCH_MAX_SAMPLES) ? TX_BATCH_MAX_SAMPLES : avail;
                size_t total_bytes = 0;
                for (uint16_t i = 0; i < to_send; i++) {
                    sample_pair_t pair;
                    if (!sample_ring_pop(&pair)) {
                        break;
                    }
                    int16_t chans[2] = { pair.ch0, pair.ch1 };
                    size_t n = ps_encode_waveform(chans, 2u,
                                                  &tx_burst_buf[total_bytes],
                                                  sizeof(tx_burst_buf) - total_bytes);
                    total_bytes += n;
                }
                if (total_bytes > 0u) {
                    (void)esp8266_tcp_send(tx_burst_buf, (uint16_t)total_bytes);
                }
            }
        } else {
            /* Discard queued samples while idle so next connect starts fresh */
            s_sample_tail = s_sample_head;
        }

        osDelay(5);
    }
}
