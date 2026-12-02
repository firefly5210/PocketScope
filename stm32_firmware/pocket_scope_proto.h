/**
 * @file    pocket_scope_proto.h
 * @brief   PocketScope binary frame protocol (C99) matching Android FrameCodec.kt
 *
 * Frame layout:
 *   [0xAA] [0x55] [Cmd:1B] [Len:1B (0..32)] [Payload:Len B] [Checksum:1B]
 *   Checksum = Cmd ^ Len ^ Payload[0] ^ ... ^ Payload[Len - 1]
 */

#ifndef POCKET_SCOPE_PROTO_H
#define POCKET_SCOPE_PROTO_H

#include <stdint.h>
#include <stddef.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

#define PS_HEADER_0             0xAAu
#define PS_HEADER_1             0x55u

#define PS_CMD_WAVEFORM_DATA    0x01u
#define PS_CMD_CONTROL_PARAM    0x10u

#define PS_MAX_PAYLOAD_LEN      32u
#define PS_FRAME_OVERHEAD       5u
#define PS_MAX_FRAME_LEN        (PS_FRAME_OVERHEAD + PS_MAX_PAYLOAD_LEN)

/* Parameter IDs for PS_CMD_CONTROL_PARAM (uint16_t paramId + int16_t value) */
#define PS_PARAM_LED_MASK       0x0001u /* bit0..7 -> PE8..PE15 (1=ON, 0=OFF) */
#define PS_PARAM_BUZZER_FREQ    0x0002u /* 0=OFF, 200..4000 Hz on PB4 (TIM3_CH1) */
#define PS_PARAM_SIGNAL_MODE    0x0003u /* 0=ADC Mic(PA1), 1=Dual-Tone Test, 2=Square Test */
#define PS_PARAM_SAMPLE_DIV     0x0004u /* 1=100Hz, 2=50Hz, 5=20Hz */
#define PS_PARAM_STREAM_EN      0x0005u /* 1=Streaming ON, 0=Paused */

typedef struct {
    uint8_t cmd;
    uint8_t len;
    uint8_t payload[PS_MAX_PAYLOAD_LEN];
} ps_frame_t;

typedef enum {
    PS_PARSE_WAIT_H0 = 0,
    PS_PARSE_WAIT_H1,
    PS_PARSE_CMD,
    PS_PARSE_LEN,
    PS_PARSE_PAYLOAD,
    PS_PARSE_CHECKSUM
} ps_parse_state_t;

typedef struct {
    ps_parse_state_t state;
    uint8_t cmd;
    uint8_t expected_len;
    uint8_t payload_idx;
    uint8_t payload[PS_MAX_PAYLOAD_LEN];
    uint32_t frames_decoded;
    uint32_t checksum_errors;
    uint32_t length_errors;
} ps_parser_t;

/**
 * @brief Compute XOR checksum over cmd, len, and payload bytes.
 */
uint8_t ps_compute_checksum(uint8_t cmd, const uint8_t *payload, uint8_t len);

/**
 * @brief Encode a generic frame into out_buf (must be at least len + 5 bytes).
 * @return Total encoded byte length, or 0 on invalid arguments.
 */
size_t ps_encode_frame(uint8_t cmd, const uint8_t *payload, uint8_t len,
                       uint8_t *out_buf, size_t out_cap);

/**
 * @brief Encode int16_t multi-channel waveform payload (CMD = 0x01, little-endian).
 * @return Total encoded byte length, or 0 on error.
 */
size_t ps_encode_waveform(const int16_t *channels, size_t channel_count,
                          uint8_t *out_buf, size_t out_cap);

/**
 * @brief Encode a control parameter command (CMD = 0x10, 4-byte LE payload).
 * @return Total encoded byte length (9), or 0 on error.
 */
size_t ps_encode_param_cmd(uint16_t param_id, int16_t target_value,
                           uint8_t *out_buf, size_t out_cap);

/**
 * @brief Decode a 4-byte PS_CMD_CONTROL_PARAM frame payload.
 */
bool ps_decode_param_cmd(const ps_frame_t *frame, uint16_t *param_id, int16_t *target_value);

/**
 * @brief Reset streaming parser state and statistics.
 */
void ps_parser_init(ps_parser_t *parser);

/**
 * @brief Feed one byte to the streaming parser.
 * @return true if a complete, checksum-valid frame was decoded into out_frame.
 */
bool ps_parser_feed_byte(ps_parser_t *parser, uint8_t byte, ps_frame_t *out_frame);

#ifdef __cplusplus
}
#endif

#endif /* POCKET_SCOPE_PROTO_H */
