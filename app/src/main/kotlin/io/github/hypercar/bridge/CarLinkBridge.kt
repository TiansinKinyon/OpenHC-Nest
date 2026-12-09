package io.github.hypercar.bridge

/** Wire contract shared by HyperCar and MiAuto. Keep both copies identical. */
internal object CarLinkBridge {
    const val SERVICE = "com.andrerinas.openheadunit.icoca.HyperCarService"
    const val HYPERCAR = "io.github.hypercar"
    const val VERSION = 1
    const val ATTACH = 1
    const val DETACH = 2
    const val KEY = 3
    const val NIGHT = 4
    const val MICROPHONE = 5
    const val READY = 6
    const val NAVIGATION = 7
    const val MUSIC = 8
    const val RECORDING = 9
    const val CLUSTER_FRAME = 10
    const val LINK = 11
    const val CALL = 12
    const val AUDIO_TAKE = 13
    const val VEHICLE_GPS = 14
    const val RETURN_TO_CAR = 15
    const val CAP_RETURN_TO_CAR = 1
    const val GPS_MAX_AGE_MS = 2_000L
    const val MAX_PCM = 8192
    const val MAX_ARTWORK = 128 * 1024
}
