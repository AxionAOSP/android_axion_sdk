/*
 * Copyright (C) 2025-2026 AxionOS
 * Copyright (C) 2026 Saikrishna1504
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.axfreeform

import android.content.Context
import android.os.Handler
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Main
import com.android.wm.shell.freeform.AxFlexibleShellBridge
import javax.inject.Inject

@SysUISingleton
class AxFlexibleWindowStartable @Inject constructor(
    @Application private val appContext: Context,
    @Main private val uiHandler: Handler,
) : CoreStartable {

    private var controller: AxFlexibleWindowController? = null

    override fun start() {
        AxFlexibleShellBridge.register { bridge ->
            if (controller == null) {
                controller = AxFlexibleWindowController(
                    context = appContext,
                    uiHandler = uiHandler,
                    shellController = bridge.shellController,
                    taskOrganizer = bridge.taskOrganizer,
                    rootTdaOrganizer = bridge.rootTdaOrganizer,
                    displayController = bridge.displayController,
                    displayImeController = bridge.displayImeController,
                    transitions = bridge.transitions,
                    splitScreenController = bridge.splitScreenController,
                    shellMainHandler = bridge.shellMainHandler,
                    mainExecutor = bridge.shellMainExecutor,
                    animHandler = bridge.shellAnimHandler,
                ).also { it.init() }
            }
        }
    }
}
