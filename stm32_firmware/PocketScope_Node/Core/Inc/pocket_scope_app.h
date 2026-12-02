/**
 * @file    pocket_scope_app.h
 * @brief   PocketScope HX32F4 FreeRTOS application (100Hz sampler + ESP8266 TCP bridge + remote control)
 */

#ifndef POCKET_SCOPE_APP_H
#define POCKET_SCOPE_APP_H

#include "stm32f4xx_hal.h"
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * @brief Create FreeRTOS sample task and initialize application state.
 *        Called inside MX_FREERTOS_Init().
 */
void pocket_scope_app_init(void);

/**
 * @brief Main communication loop running inside CubeMX's defaultTask.
 */
void pocket_scope_comm_task_run(void);

/**
 * @brief TIM2 100Hz period-elapsed hook (called from HAL_TIM_PeriodElapsedCallback).
 */
void pocket_scope_on_tim2_elapsed(void);

#ifdef __cplusplus
}
#endif

#endif /* POCKET_SCOPE_APP_H */
