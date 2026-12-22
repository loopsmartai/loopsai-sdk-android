package com.loopsai.chat.internal

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.webkit.PermissionRequest
import android.webkit.ValueCallback

internal class LoopsFileChooserCallbackHolder {
    private var pending: ValueCallback<Array<Uri>>? = null

    val isPending: Boolean
        get() = pending != null

    fun set(callback: ValueCallback<Array<Uri>>?) {
        try {
            pending?.onReceiveValue(null)
        } catch (_: Exception) {
        }
        pending = callback
    }

    fun deliver(uris: Array<Uri>?) {
        val callback = pending
        pending = null
        try {
            callback?.onReceiveValue(uris)
        } catch (_: Exception) {
        }
    }

    fun cancel() {
        deliver(null)
    }
}

internal object LoopsWebMediaHelper {
    fun filterSupportedMediaResources(resources: Array<String>): List<String> =
        resources.distinct().filter {
            it == PermissionRequest.RESOURCE_VIDEO_CAPTURE || it == PermissionRequest.RESOURCE_AUDIO_CAPTURE
        }

    fun requiredAndroidPermissions(resources: List<String>): List<String> =
        resources.mapNotNull {
            when (it) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Manifest.permission.CAMERA
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Manifest.permission.RECORD_AUDIO
                else -> null
            }
        }.distinct()

    fun grantableResources(requestedResources: List<String>, grantedPermissions: Map<String, Boolean>): Array<String> =
        requestedResources.filter { resource ->
            val permission = when (resource) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Manifest.permission.CAMERA
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Manifest.permission.RECORD_AUDIO
                else -> null
            }
            permission != null && grantedPermissions[permission] == true
        }.toTypedArray()

    fun normalizeAcceptTypes(acceptTypes: Array<String>?): List<String> =
        acceptTypes.orEmpty()
            .flatMap { it.split(",") }
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "*/*" }

    fun resolveMimeConfig(acceptTypes: Array<String>?): Pair<String, Array<String>?> {
        val normalized = normalizeAcceptTypes(acceptTypes)
        if (normalized.isEmpty()) return "*/*" to null
        if (normalized.all { it.startsWith("image/") }) return "image/*" to normalized.toTypedArray()
        if (normalized.size == 1 && normalized[0].contains("/")) return normalized[0] to null
        return "*/*" to normalized.filter { it.contains("/") }.takeIf { it.isNotEmpty() }?.toTypedArray()
    }

    fun isSafePickerUri(
        scheme: String?,
        authority: String?,
        hostPackageName: String,
        providerPackageName: String?
    ): Boolean {
        if (!scheme.equals("content", ignoreCase = true)) return false
        val rawAuthority = authority?.trim()
        val hasUserPrefix = rawAuthority?.contains('@') == true
        val cleanAuthority = rawAuthority?.substringAfterLast('@')?.trim()
        if (cleanAuthority.isNullOrBlank()) return false
        val resolvedProvider = if (hasUserPrefix) null else providerPackageName?.trim()?.takeIf { it.isNotEmpty() }
        if (resolvedProvider != null) {
            return resolvedProvider != hostPackageName
        }
        if (cleanAuthority.equals(hostPackageName, ignoreCase = true)) return false
        if (cleanAuthority.startsWith("$hostPackageName.", ignoreCase = true)) return false
        return true
    }

    fun filterSafePickerUris(
        uris: List<Uri>,
        hostPackageName: String,
        resolveProviderPackage: (String) -> String?
    ): Array<Uri>? {
        val safe = uris.filter { uri ->
            val rawAuthority = uri.authority?.trim()
            val hasUserPrefix = rawAuthority?.contains('@') == true
            val cleanAuthority = rawAuthority?.substringAfterLast('@')?.trim()
            isSafePickerUri(
                scheme = uri.scheme,
                authority = rawAuthority,
                hostPackageName = hostPackageName,
                providerPackageName = if (hasUserPrefix) null else cleanAuthority?.takeIf { it.isNotEmpty() }?.let(resolveProviderPackage)
            )
        }
        return safe.takeIf { it.isNotEmpty() }?.toTypedArray()
    }

    fun extractPickerUris(resultCode: Int, data: Intent?): Array<Uri>? {
        if (resultCode != Activity.RESULT_OK || data == null) return null
        val clip = data.clipData
        if (clip != null && clip.itemCount > 0) {
            return Array(clip.itemCount) { index -> clip.getItemAt(index).uri }
        }
        return data.data?.let { arrayOf(it) }
    }
}
