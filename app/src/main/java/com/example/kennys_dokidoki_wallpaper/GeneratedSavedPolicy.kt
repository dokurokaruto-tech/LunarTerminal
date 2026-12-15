package com.example.kennys_dokidoki_wallpaper

object GeneratedSavedPolicy {
    fun isSaved(uri: String, savedKeys: Set<String>): Boolean {
        if (savedKeys.isEmpty()) return false
        val ref = GeneratedImageIdentity.remoteRef(uri) ?: return false
        return GeneratedImageIdentity.savedLookupKeys(ref).any { it in savedKeys }
    }
}
