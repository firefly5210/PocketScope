/**
 * @file    pocket_scope_proto.c
 * @brief   PocketScope binary frame protocol (C99) implementation
 */

#include "pocket_scope_proto.h"
#include <string.h>

uint8_t ps_compute_checksum(uint8_t cmd, const uint8_t *payload, uint8_t len)
{
    uint8_t x = (uint8_t)(cmd ^ len);
    if (payload != NULL) {
        for (uint8_t i = 0; i < len; i++) {
            x ^= payload[i];
        }
    }
    return x;
}

size_t ps_encode_frame(uint8_t cmd, const uint8_t *payload, uint8_t len,
                       uint8_t *out_buf, size_t out_cap)
{
    if (out_buf == NULL || len > PS_MAX_PAYLOAD_LEN) {
        return 0;
    }
    if (len > 0 && payload == NULL) {
        return 0;
    }
    size_t total_len = (size_t)PS_FRAME_OVERHEAD + (size_t)len;
    if (out_cap < total_len) {
        return 0;
    }

    out_buf[0] = PS_HEADER_0;
    out_buf[1] = PS_HEADER_1;
    out_buf[2] = cmd;
    out_buf[3] = len;
    if (len > 0) {
        memcpy(&out_buf[4], payload, len);
    }
    out_buf[4u + len] = ps_compute_checksum(cmd, payload, len);
    return total_len;
}

size_t ps_encode_waveform(const int16_t *channels, size_t channel_count,
                          uint8_t *out_buf, size_t out_cap)
{
    if (channels == NULL || channel_count == 0 || (channel_count * 2u) > PS_MAX_PAYLOAD_LEN) {
        return 0;
    }

    uint8_t payload[PS_MAX_PAYLOAD_LEN];
    for (size_t i = 0; i < channel_count; i++) {
        uint16_t u = (uint16_t)channels[i];
        payload[i * 2u]      = (uint8_t)(u & 0xFFu);
        payload[i * 2u + 1u] = (uint8_t)((u >> 8) & 0xFFu);
    }
    return ps_encode_frame(PS_CMD_WAVEFORM_DATA, payload, (uint8_t)(channel_count * 2u), out_buf, out_cap);
}

size_t ps_encode_param_cmd(uint16_t param_id, int16_t target_value,
                           uint8_t *out_buf, size_t out_cap)
{
    uint16_t uval = (uint16_t)target_value;
    uint8_t payload[4];
    payload[0] = (uint8_t)(param_id & 0xFFu);
    payload[1] = (uint8_t)((param_id >> 8) & 0xFFu);
    payload[2] = (uint8_t)(uval & 0xFFu);
    payload[3] = (uint8_t)((uval >> 8) & 0xFFu);
    return ps_encode_frame(PS_CMD_CONTROL_PARAM, payload, 4u, out_buf, out_cap);
}

bool ps_decode_param_cmd(const ps_frame_t *frame, uint16_t *param_id, int16_t *target_value)
{
    if (frame == NULL || param_id == NULL || target_value == NULL) {
        return false;
    }
    if (frame->cmd != PS_CMD_CONTROL_PARAM || frame->len != 4u) {
        return false;
    }

    uint16_t id = (uint16_t)frame->payload[0] | ((uint16_t)frame->payload[1] << 8);
    uint16_t val = (uint16_t)frame->payload[2] | ((uint16_t)frame->payload[3] << 8);
    *param_id = id;
    *target_value = (int16_t)val;
    return true;
}

void ps_parser_init(ps_parser_t *parser)
{
    if (parser == NULL) {
        return;
    }
    memset(parser, 0, sizeof(*parser));
    parser->state = PS_PARSE_WAIT_H0;
}

bool ps_parser_feed_byte(ps_parser_t *parser, uint8_t byte, ps_frame_t *out_frame)
{
    if (parser == NULL) {
        return false;
    }

    switch (parser->state) {
        case PS_PARSE_WAIT_H0:
            if (byte == PS_HEADER_0) {
                parser->state = PS_PARSE_WAIT_H1;
            }
            break;

        case PS_PARSE_WAIT_H1:
            if (byte == PS_HEADER_1) {
                parser->state = PS_PARSE_CMD;
            } else if (byte == PS_HEADER_0) {
                parser->state = PS_PARSE_WAIT_H1;
            } else {
                parser->state = PS_PARSE_WAIT_H0;
            }
            break;

        case PS_PARSE_CMD:
            parser->cmd = byte;
            parser->state = PS_PARSE_LEN;
            break;

        case PS_PARSE_LEN:
            if (byte > PS_MAX_PAYLOAD_LEN) {
                parser->length_errors++;
                parser->state = (byte == PS_HEADER_0) ? PS_PARSE_WAIT_H1 : PS_PARSE_WAIT_H0;
            } else {
                parser->expected_len = byte;
                parser->payload_idx = 0;
                parser->state = (byte == 0u) ? PS_PARSE_CHECKSUM : PS_PARSE_PAYLOAD;
            }
            break;

        case PS_PARSE_PAYLOAD:
            parser->payload[parser->payload_idx++] = byte;
            if (parser->payload_idx >= parser->expected_len) {
                parser->state = PS_PARSE_CHECKSUM;
            }
            break;

        case PS_PARSE_CHECKSUM: {
            uint8_t expected = ps_compute_checksum(parser->cmd, parser->payload, parser->expected_len);
            parser->state = PS_PARSE_WAIT_H0;
            if (byte == expected) {
                parser->frames_decoded++;
                if (out_frame != NULL) {
                    out_frame->cmd = parser->cmd;
                    out_frame->len = parser->expected_len;
                    if (parser->expected_len > 0u) {
                        memcpy(out_frame->payload, parser->payload, parser->expected_len);
                    }
                }
                return true;
            } else {
                parser->checksum_errors++;
                if (byte == PS_HEADER_0) {
                    parser->state = PS_PARSE_WAIT_H1;
                }
            }
            break;
        }

        default:
            parser->state = PS_PARSE_WAIT_H0;
            break;
    }

    return false;
}
