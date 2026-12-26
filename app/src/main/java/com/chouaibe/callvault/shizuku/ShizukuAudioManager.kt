package com.chouaibe.callvault.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import com.chouaibe.callvault.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

enum class ShizukuStatus(val label: String) {
    NOT_INSTALLED("Shizuku Not Installed"),
    NOT_RUNNING("Shizuku Stopped"),
    NEEDS_PERMISSION("Permission Needed"),
    READY("HD VOICE_CALL Ready")
}

class ShizukuAudioManager(private val context: Context) {

    private val _status = MutableStateFlow(ShizukuStatus.NOT_INSTALLED)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    @Volatile
    private var boundService: IShizukuCallAudioService? = null

    @Volatile
    private var pendingLatch: CountDownLatch? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuCallAudioService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("callvault_audio")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service != null && service.pingBinder()) {
                boundService = IShizukuCallAudioService.Stub.asInterface(service)
            }
            pendingLatch?.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        boundService = null
        refreshStatus()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
            refreshStatus()
        }
    }

    init {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }
        refreshStatus()
    }

    fun refreshStatus(): ShizukuStatus {
        val newStatus = computeStatus()
        _status.value = newStatus
        return newStatus
    }

    private fun computeStatus(): ShizukuStatus {
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            return if (isShizukuInstalled()) ShizukuStatus.NOT_RUNNING else ShizukuStatus.NOT_INSTALLED
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        return if (granted) ShizukuStatus.READY else ShizukuStatus.NEEDS_PERMISSION
    }

    fun isShizukuInstalled(): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        }.getOrDefault(false)
    }

    fun requestPermission() {
        runCatching {
            if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            } else {
                refreshStatus()
            }
        }
    }

    fun openShizukuApp(activityContext: Context) {
        val launch = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activityContext.startActivity(launch)
        } else {
            val webIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://shizuku.rikka.app/download/")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { activityContext.startActivity(webIntent) }
        }
    }

    /**
     * Binds to ShizukuCallAudioService (running as shell UID 2000) synchronously from a worker thread.
     */
    fun bindServiceBlocking(timeoutMs: Long = 3500L): IShizukuCallAudioService? {
        if (refreshStatus() != ShizukuStatus.READY) return null
        val existing = boundService
        if (existing != null && runCatching { existing.asBinder().pingBinder() }.getOrDefault(false)) {
            return existing
        }

        val latch = CountDownLatch(1)
        pendingLatch = latch
        return runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            val svc = boundService
            if (svc != null && runCatching { svc.asBinder().pingBinder() }.getOrDefault(false)) {
                svc
            } else {
                null
            }
        }.getOrNull()
    }

    fun unbindService() {
        val svc = boundService
        boundService = null
        runCatching { svc?.stopCapture() }
        runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
    }

    companion object {
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 7701
    }
}
