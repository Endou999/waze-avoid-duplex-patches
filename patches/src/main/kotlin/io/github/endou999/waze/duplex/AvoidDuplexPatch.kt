package io.github.endou999.waze.duplex

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.booleanOption
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.stringOption
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction

private const val DEFAULT_ZONES =
    "Duplex A86 Sud:48.8022,2.1643,350,400;Duplex A86 Nord:48.8518,2.1523,350,400"

private const val CONFIG_CLASS = "Lio/github/endou999/waze/extension/duplex/DuplexConfig;"
private const val EXT_CLASS = "Lio/github/endou999/waze/extension/duplex/DuplexAvoidance;"
private const val ROUTE_MANAGER = "Lcom/waze/navigate/ActiveNavigationRouteNativeManagerBase;"
private const val ETA_MANAGER = "Lcom/waze/navigate/NavigationSessionEtaNativeManagerBase;"
private const val DRIVE_MANAGER = "Lcom/waze/navigate/DriveToNativeManager;"
private const val APP_CLASS = "Lcom/waze/mobile/WazeMobileApplication;"
private const val ROUTE_MODEL_CLASS = "Lcom/waze/modules/routing/ax;"
private const val ROUTING_RESPONSE_CLASS = "Lcom/waze/modules/routing/ef;"

private val COMPATIBILITY_WAZE = Compatibility(
    name = "Waze",
    packageName = "com.waze",
    apkFileType = ApkFileType.APKM,
    appIconColor = 0x33CCFF,
)

private fun escapeSmaliString(value: String): String =
    value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

@Suppress("unused")
val avoidDuplexPatch = bytecodePatch(
    name = "Avoid Duplex A86",
    description = "Detects routes passing through the Duplex A86 toll tunnel (Sud & Nord) and silently injects a bypass waypoint via BRouter while keeping all other toll roads enabled (avoidTolls = false).",
    default = true,
) {
    compatibleWith(COMPATIBILITY_WAZE)

    extendWith("extensions/waze/avoid-duplex.mpe")

    val avoidZones by stringOption(
        key = "avoidZones",
        default = DEFAULT_ZONES,
        title = "Banned toll zones",
        description = "Semicolon-separated list of Name:lat,lon,detectRadiusM,nogoRadiusM zones to bypass.",
    )

    val showToast by booleanOption(
        key = "showToast",
        default = true,
        title = "Show bypass toast",
        description = "Displays a brief toast message when a bypass waypoint is injected.",
    )

    execute {
        val zonesValue = avoidZones?.trim().takeUnless { it.isNullOrEmpty() } ?: DEFAULT_ZONES
        val toastValue = showToast ?: true

        // 1. Patch build-time configuration stubs inside DuplexConfig.
        val configDef = mutableClassDefBy(CONFIG_CLASS)
        val zonesMethod = configDef.methods.singleOrNull {
            it.name == "zonesConfig" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;" && it.implementation != null
        } ?: throw PatchException("avoidDuplexPatch: DuplexConfig.zonesConfig() not found")
        zonesMethod.addInstructions(
            0,
            """
                const-string v0, "${escapeSmaliString(zonesValue)}"
                return-object v0
            """.trimIndent(),
        )

        val toastMethod = configDef.methods.singleOrNull {
            it.name == "showToast" && it.parameterTypes.isEmpty() && it.returnType == "Z" && it.implementation != null
        } ?: throw PatchException("avoidDuplexPatch: DuplexConfig.showToast() not found")
        val toastConst = if (toastValue) "0x1" else "0x0"
        toastMethod.addInstructions(
            0,
            """
                const/4 v0, $toastConst
                return v0
            """.trimIndent(),
        )

        // 2. Capture Application context on WazeMobileApplication.onCreate().
        val appDef = mutableClassDefBy(APP_CLASS)
        val onCreate = appDef.methods.singleOrNull {
            it.name == "onCreate" && it.parameterTypes.isEmpty() && it.returnType == "V" && it.implementation != null
        } ?: throw PatchException("avoidDuplexPatch: WazeMobileApplication.onCreate() not found")
        onCreate.addInstructions(
            0,
            "invoke-static/range {p0 .. p0}, $EXT_CLASS->init(Landroid/content/Context;)V",
        )

        // 3. Capture DriveToNativeManager instance right before return-void (never before super.<init>).
        val driveDef = mutableClassDefBy(DRIVE_MANAGER)
        val initMethods = driveDef.methods.filter { it.name == "<init>" && it.implementation != null }
        if (initMethods.isEmpty()) {
            throw PatchException("avoidDuplexPatch: DriveToNativeManager.<init> not found")
        }
        for (initMethod in initMethods) {
            val insns = initMethod.implementation!!.instructions.toList()
            val returns = insns.indices.filter { insns[it].opcode == Opcode.RETURN_VOID }
            for (idx in returns.reversed()) {
                initMethod.addInstructions(
                    idx,
                    "invoke-static/range {p0 .. p0}, $EXT_CLASS->registerDriveManager(Ljava/lang/Object;)V",
                )
            }
        }

        // 4. Hook ActiveNavigationRouteNativeManagerBase JNI callbacks (unobfuscated by JNI contract).
        val routeDef = mutableClassDefBy(ROUTE_MANAGER)

        val geoMethod = routeDef.methods.singleOrNull {
            it.name == "onRouteGeometryUpdatedJNI" && it.parameterTypes.singleOrNull() == "[B" && it.implementation != null
        } ?: throw PatchException("avoidDuplexPatch: onRouteGeometryUpdatedJNI([B) not found")
        geoMethod.addInstructions(
            0,
            "invoke-static/range {p1 .. p1}, $EXT_CLASS->onRouteGeometry([B)V",
        )

        routeDef.methods.singleOrNull {
            it.name == "onNavigationRouteChangedJNI" && it.parameterTypes.singleOrNull() == "[B" && it.implementation != null
        }?.addInstructions(
            0,
            "invoke-static/range {p1 .. p1}, $EXT_CLASS->onNavigationRoute([B)V",
        )

        routeDef.methods.singleOrNull {
            it.name == "onTollInfoUpdateJNI" &&
                it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == "Ljava/lang/String;" &&
                it.parameterTypes[1] == "[B" &&
                it.implementation != null
        }?.addInstructions(
            0,
            "invoke-static/range {p2 .. p2}, $EXT_CLASS->onTollInfo([B)V",
        )

        for (clearName in listOf("onRoutingDestinationClearJNI", "onRoutingIdClearedJNI")) {
            routeDef.methods.singleOrNull {
                it.name == clearName && it.parameterTypes.isEmpty() && it.implementation != null
            }?.addInstructions(
                0,
                "invoke-static {}, $EXT_CLASS->onRouteCleared()V",
            )
        }

        // 5. Hook NavigationSessionEtaNativeManagerBase.onWaypointPositionChangedJNI([B) for accurate stop detection.
        runCatching {
            val etaDef = mutableClassDefBy(ETA_MANAGER)
            etaDef.methods.singleOrNull {
                it.name == "onWaypointPositionChangedJNI" && it.parameterTypes.singleOrNull() == "[B" && it.implementation != null
            }?.addInstructions(
                0,
                "invoke-static/range {p1 .. p1}, $EXT_CLASS->onWaypointPosition([B)V",
            )
        }.onFailure {
            println("avoidDuplexPatch: optional ETA waypoint hook skipped: ${it.message}")
        }

        // 6. Optional TripOverview route description decorator (com.waze.modules.routing.ax.p() -> String).
        runCatching {
            val routeModel = mutableClassDefBy(ROUTE_MODEL_CLASS)
            val getDesc = routeModel.methods.singleOrNull {
                it.name == "p" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;" && it.implementation != null
            }
            if (getDesc != null) {
                val insns = getDesc.implementation!!.instructions.toList()
                val returns = insns.indices.filter { insns[it].opcode == Opcode.RETURN_OBJECT }
                for (idx in returns.reversed()) {
                    val reg = (insns[idx] as OneRegisterInstruction).registerA
                    getDesc.addInstructions(
                        idx,
                        """
                            invoke-static/range {v$reg .. v$reg}, $EXT_CLASS->decorateRouteDescription(Ljava/lang/String;)Ljava/lang/String;
                            move-result-object v$reg
                        """.trimIndent(),
                    )
                }
                println("avoidDuplexPatch: TripOverview description badge hook installed")
            }
        }.onFailure {
            println("avoidDuplexPatch: optional TripOverview hook skipped: ${it.message}")
        }

        // 7. Optional RoutingResponse post-sort (runs right before return-void, AFTER Forsigh's comparator at index 0).
        runCatching {
            val responseDef = mutableClassDefBy(ROUTING_RESPONSE_CLASS)
            val ctor = responseDef.methods.singleOrNull {
                it.name == "<init>" &&
                    it.implementation != null &&
                    it.parameterTypes.size >= 2 &&
                    it.parameterTypes[1] == "Ljava/util/List;"
            }
            if (ctor != null) {
                val insns = ctor.implementation!!.instructions.toList()
                val returns = insns.indices.filter { insns[it].opcode == Opcode.RETURN_VOID }
                for (idx in returns.reversed()) {
                    ctor.addInstructions(
                        idx,
                        "invoke-static/range {p0 .. p0}, $EXT_CLASS->onRoutingResponseBuilt(Ljava/lang/Object;)V",
                    )
                }
                println("avoidDuplexPatch: RoutingResponse post-sort hook installed")
            }
        }.onFailure {
            println("avoidDuplexPatch: optional RoutingResponse hook skipped: ${it.message}")
        }

        println("avoidDuplexPatch: v1.2.0 hooks installed (zones=$zonesValue, showToast=$toastValue)")
    }
}
