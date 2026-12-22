package com.alban.ebike.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.alban.ebike.MainActivity
import com.alban.ebike.companion.DashboardLauncher
import com.alban.ebike.companion.BikeArrivalNotification
import com.alban.ebike.bluetooth.BikeGattClient
import com.alban.ebike.data.BikeSettingsStore
import com.alban.ebike.data.RideStateStore
import com.alban.ebike.location.RideLocationEngine
import com.alban.ebike.firmware.FirmwareUpdater
import com.alban.ebike.firmware.FirmwareUpdateStore
import com.alban.ebike.firmware.UpdatePhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.sample
import androidx.core.content.ContextCompat
import android.Manifest

@OptIn(kotlinx.coroutines.FlowPreview::class)
class RideService : Service() {
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.IO)
    private lateinit var gattClient: BikeGattClient
    private lateinit var locationEngine: RideLocationEngine
    private lateinit var settings: BikeSettingsStore
    private lateinit var firmwareUpdater: FirmwareUpdater
    private lateinit var wakeLock: PowerManager.WakeLock
    private var notificationStarted = false
    private var dashboardOpenedForConnection = false
    private var locationStarted = false
    private var associationPending = false

    override fun onCreate() {
        super.onCreate()
        com.alban.ebike.data.RideTrackJournal.initialize(this)
        createNotificationChannel()
        locationEngine = RideLocationEngine(this)
        settings = BikeSettingsStore(this)
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:ride",
        ).apply { setReferenceCounted(false) }
        gattClient = BikeGattClient(
            context = this,
            onReady = {
                if (associationPending) return@BikeGattClient
                RideStateStore.setBluetoothReady(true)
                acquireWakeLock()
                if (!FirmwareUpdateStore.state.value.busy) serviceScope.launch {
                    gattClient.setWheelCircumference(settings.circumferenceMm.first())
                }
                firmwareUpdater.connected()
                updateNotification(statusMessage())
                openDashboard()
            },
            onTelemetry = RideStateStore::ingestTelemetry,
            onStatus = RideStateStore::setBluetoothStatus,
            onFirmwareInfo = FirmwareUpdateStore::info,
            onDisconnected = {
                BikeArrivalNotification.dismiss(this)
                RideStateStore.setBluetoothReady(false)
                if (!locationStarted && !FirmwareUpdateStore.state.value.busy) releaseWakeLock()
                dashboardOpenedForConnection = false
                updateNotification(statusMessage())
            },
        )
        if (FirmwareUpdateStore.state.value.busy) FirmwareUpdateStore.update {
            it.copy(phase = UpdatePhase.ERROR, detail = "Service redémarré : vérifiez la version de l’ESP32 avant de réessayer.")
        }
        firmwareUpdater = FirmwareUpdater(serviceScope, gattClient, cacheDir)
        serviceScope.launch {
            FirmwareUpdateStore.state.sample(500).collect { state ->
                if (state.busy) {
                    acquireWakeLock()
                    updateNotification("Ne pas utiliser le VAE · ${state.detail}")
                } else updateNotification(statusMessage())
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val allowLocation = canRecordLocation(intent?.getBooleanExtra(EXTRA_VISIBLE, false) == true)
        if (!startAsForeground(allowLocation)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_ASSOCIATE) {
            if (FirmwareUpdateStore.state.value.busy) return START_STICKY
            associationPending = true
            // The single-connection peripheral must advertise for Android's
            // association picker; release our direct GATT connection first.
            gattClient.stop()
            RideStateStore.setBluetoothReady(false)
            dashboardOpenedForConnection = false
            updateNotification("Association ESP32 en cours")
            return START_STICKY
        }
        if (intent?.action == ACTION_RESUME) associationPending = false
        if (associationPending) return START_STICKY
        gattClient.start()
        if (allowLocation) {
            locationEngine.start()
            locationStarted = true
            acquireWakeLock()
        } else {
            RideStateStore.setGpsStatus("Autorisation GPS nécessaire · ouvrir l’application")
        }
        updateNotification(statusMessage())
        when (intent?.action) {
            ACTION_INSTALL_FIRMWARE -> firmwareUpdater.install()
            ACTION_CHECK_FIRMWARE -> firmwareUpdater.check(force = true)
            ACTION_SET_CIRCUMFERENCE -> {
                if (FirmwareUpdateStore.state.value.busy) return START_STICKY
                intent.getIntExtra(EXTRA_CIRCUMFERENCE_MM, -1)
                    .takeIf { it in 1000..4000 }
                    ?.let { gattClient.setWheelCircumference(it) }
            }
            ACTION_TOGGLE_MODE -> {
                if (FirmwareUpdateStore.state.value.busy) return START_STICKY
                val state = RideStateStore.state.value
                if (state.bluetoothReady && state.modeSupported) serviceScope.launch {
                    gattClient.setWheelCircumference(settings.circumferenceMm.first(), !state.speedMode)
                }
            }
            else -> Unit
        }
        return START_STICKY
    }

    override fun onDestroy() {
        BikeArrivalNotification.dismiss(this)
        gattClient.close()
        locationEngine.stop()
        RideStateStore.setBluetoothReady(false)
        RideStateStore.setBluetoothStatus("Service arrêté")
        RideStateStore.setGpsStatus("GPS arrêté")
        releaseWakeLock()
        serviceJob.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startAsForeground(allowLocation: Boolean): Boolean {
        var serviceTypes = 0
        if (android.os.Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            serviceTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        if (allowLocation) serviceTypes = serviceTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (serviceTypes == 0) return false
        notificationStarted = true
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification("Recherche de l’ESP32"),
            serviceTypes,
        )
        return true
    }

    private fun statusMessage(): String =
        (if (locationStarted) "GPS actif" else "GPS en attente") +
            (if (RideStateStore.state.value.bluetoothReady) " · ESP32 connecté" else " · recherche ESP32")

    private fun updateNotification(message: String) {
        if (!notificationStarted) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, notification(message))
    }

    private fun notification(message: String) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.ic_menu_compass)
        .setContentTitle("E-BikeCockpit")
        .setContentText(message)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Arrêter", PendingIntent.getService(
            this, 1, Intent(this, RideService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        ))
        .build()

    private fun createNotificationChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "E-BikeCockpit enregistrement", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun canRecordLocation(fromVisibleActivity: Boolean): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED) return false
        // Automatic start from a companion callback needs all-the-time location
        // permission on Android 10+. The onboarding screen asks for it once.
        return fromVisibleActivity || locationStarted ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    @android.annotation.SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (!wakeLock.isHeld) wakeLock.acquire()
    }

    private fun releaseWakeLock() {
        if (wakeLock.isHeld) wakeLock.release()
    }

    private fun openDashboard() {
        if (dashboardOpenedForConnection) return
        dashboardOpenedForConnection = DashboardLauncher.openIfUnlocked(this)
    }

    companion object {
        private const val ACTION_INSTALL_FIRMWARE = "com.alban.ebike.INSTALL_FIRMWARE"
        private const val ACTION_CHECK_FIRMWARE = "com.alban.ebike.CHECK_FIRMWARE"

        fun installFirmware(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, RideService::class.java)
                .setAction(ACTION_INSTALL_FIRMWARE).putExtra(EXTRA_VISIBLE, context is android.app.Activity))
        }

        fun checkFirmware(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, RideService::class.java)
                .setAction(ACTION_CHECK_FIRMWARE).putExtra(EXTRA_VISIBLE, context is android.app.Activity))
        }
        private const val ACTION_TOGGLE_MODE = "com.alban.ebike.TOGGLE_MODE"
        fun toggleMode(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, RideService::class.java)
                .setAction(ACTION_TOGGLE_MODE).putExtra(EXTRA_VISIBLE, context is android.app.Activity))
        }
        private const val CHANNEL_ID = "ebike_ride"
        private const val NOTIFICATION_ID = 41
        private const val ACTION_SET_CIRCUMFERENCE = "com.alban.ebike.SET_CIRCUMFERENCE"
        private const val EXTRA_CIRCUMFERENCE_MM = "circumference_mm"
        private const val EXTRA_VISIBLE = "visible_activity"
        private const val ACTION_STOP = "com.alban.ebike.STOP"
        private const val ACTION_ASSOCIATE = "com.alban.ebike.ASSOCIATE"
        private const val ACTION_RESUME = "com.alban.ebike.RESUME_AFTER_ASSOCIATION"

        fun resumeAfterAssociation(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, RideService::class.java)
                .setAction(ACTION_RESUME).putExtra(EXTRA_VISIBLE, context is android.app.Activity))
        }

        fun prepareAssociation(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, RideService::class.java)
                .setAction(ACTION_ASSOCIATE).putExtra(EXTRA_VISIBLE, true))
        }

        fun start(context: Context) {
            val intent = Intent(context, RideService::class.java)
                .putExtra(EXTRA_VISIBLE, context is android.app.Activity)
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        fun setWheelCircumference(context: Context, circumferenceMm: Int) {
            val intent = Intent(context, RideService::class.java).apply {
                action = ACTION_SET_CIRCUMFERENCE
                putExtra(EXTRA_VISIBLE, context is android.app.Activity)
                putExtra(EXTRA_CIRCUMFERENCE_MM, circumferenceMm)
            }
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }
    }
}
