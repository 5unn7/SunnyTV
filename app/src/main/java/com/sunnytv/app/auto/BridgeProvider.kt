package com.sunnytv.app.auto

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Binder
import android.os.Bundle

/**
 * The meeting point with the car display helper, which runs with shell rights.
 * Only the shell user may call it, and it only swaps binders.
 */
class BridgeProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val uid = Binder.getCallingUid()
        if (uid != 2000 /* shell */ && uid != 0) return null
        if (method != "hello") return null
        val helper = extras?.getBinder("b") ?: return null
        CarApps.onHelper(helper)
        return Bundle().apply { putBinder("b", CarApps.token) }
    }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
