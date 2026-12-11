package com.topjohnwu.magisk.core.utils

import android.content.Context
import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.superuser.Shell
import java.io.File

open class ShellInit : Shell.Initializer() {
    override fun onInit(context: Context, shell: Shell): Boolean {
        shell.newJob().apply {
            add("export ASH_STANDALONE=1")
            add("export BOOTMODE=true")
            if (shell.isRoot) {
                add("export MAGISKTMP=\$(magisk --path)")
            }
        }.exec()

        val bb = resolveBusybox(context, shell)
        shell.newJob().add("exec $bb sh").exec()
        return true
    }

    companion object {
        private val bbLock = Any()

        @Volatile
        var busyboxPath: String? = null
            private set

        fun newBuilder(
            context: Context = AppContext,
            init: Class<out Shell.Initializer> = ShellInit::class.java
        ): Shell.Builder = Shell.Builder.create()
            .setFlags(Shell.FLAG_MOUNT_MASTER)
            .setInitializers(init)
            .setContext(context)
            .setTimeout(2)

        private fun resolveBusybox(context: Context, shell: Shell): String {
            val localBB = File(context.applicationInfo.nativeLibraryDir, "libbusybox.so").path
            if (!shell.isRoot) return localBB

            synchronized(bbLock) {
                busyboxPath?.let { return it }

                // Test if we can properly execute stuff in /data
                Info.noDataExec = !shell.newJob()
                    .add("$localBB sh -c '$localBB true'").exec().isSuccess

                val resolved = if (Info.noDataExec) {
                    // Copy it out of /data to workaround Samsung bullshit
                    shell.newJob().add(
                        "if [ -x \$MAGISKTMP/.magisk/busybox/busybox ]; then",
                        "  cp -af $localBB \$MAGISKTMP/.magisk/busybox/busybox",
                        "  echo \$MAGISKTMP/.magisk/busybox/busybox",
                        "else",
                        "  cp -af $localBB /dev/busybox",
                        "  echo /dev/busybox",
                        "fi"
                    ).to(ArrayList()).exec().out.lastOrNull()?.ifEmpty { null } ?: "/dev/busybox"
                } else {
                    localBB
                }
                busyboxPath = resolved
                return resolved
            }
        }
    }
}

class MainShellInit : ShellInit() {
    override fun onInit(context: Context, shell: Shell): Boolean {
        if (shell.isRoot) {
            Info.isRooted = true
            RootUtils.bindTask?.let { shell.execTask(it) }
            RootUtils.bindTask = null
        }
        if (!super.onInit(context, shell)) return false
        shell.newJob().apply {
            add(context.assets.open("app_functions.sh"))
            if (shell.isRoot) {
                add(context.assets.open("util_functions.sh"))
            }
        }.exec()
        Info.init(shell)
        return true
    }
}
