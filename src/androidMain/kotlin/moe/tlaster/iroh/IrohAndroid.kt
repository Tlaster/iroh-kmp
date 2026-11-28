package moe.tlaster.iroh

import android.content.Context

public object IrohAndroid {
    /** Installs the process-wide application context for iroh's system DNS resolver. Call before binding. */
    @JvmStatic
    public fun initialize(context: Context) {
        System.loadLibrary("iroh_kmp_ffi")
        installContext(requireNotNull(context.applicationContext) { "Application context is unavailable" })
    }

    @JvmStatic
    private external fun installContext(context: Context)
}
