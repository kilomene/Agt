package com.novainc.agt.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs

/**
 * Reads the phone facts from Android itself: model and
 * Android version from Build, CPU ABI list from
 * Build.SUPPORTED_ABIS in the phone preference order, total
 * RAM from ActivityManager totalMem, free storage from
 * StatFs over the app files directory. The owner never has
 * to know or type any of it. Every read is guarded: a value
 * Android will not give reads as unknown and the profile
 * logic takes the safe side.
 */
object DeviceDetection {

    fun detect(
        context: Context,
        overrideWord: String? = null,
        bootstrapPackBytes: Long = 0L,
        downloadPublished: Boolean = false,
        forceFullProfile: Boolean = false
    ): DetectedDevice {
        val app = context.applicationContext
        val totalRam = try {
            val manager = app.getSystemService(
                Context.ACTIVITY_SERVICE
            ) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            manager?.getMemoryInfo(info)
            info.totalMem
        } catch (e: Exception) {
            0L
        }
        val freeStorage = try {
            StatFs(app.filesDir.absolutePath).availableBytes
        } catch (e: Exception) {
            0L
        }
        val manufacturer = (Build.MANUFACTURER ?: "").trim()
        val model = (Build.MODEL ?: "").trim()
        val phoneName = when {
            model.isEmpty() -> manufacturer
            manufacturer.isEmpty() -> model
            model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> manufacturer + " " + model
        }
        return DeviceProfile.detect(
            model = phoneName,
            androidRelease = Build.VERSION.RELEASE ?: "",
            sdkInt = Build.VERSION.SDK_INT,
            supportedAbis = Build.SUPPORTED_ABIS?.toList()
                ?: emptyList(),
            totalRamBytes = totalRam,
            freeStorageBytes = freeStorage,
            overrideWord = overrideWord,
            bootstrapPackBytes = bootstrapPackBytes,
            downloadPublished = downloadPublished,
            forceFullProfile = forceFullProfile,
            cpuCores = try {
                Runtime.getRuntime().availableProcessors()
            } catch (e: Exception) { 0 }
        )
    }
}
