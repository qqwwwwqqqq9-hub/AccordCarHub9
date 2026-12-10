package com.accord.carhub

data class ObdData(
    val speed: Int = 0,
    val rpm: Int = 0,
    val coolant: Int = 0,
    val volts: Double = 0.0,
    val fuel: Int = -1,
    val load: Int = -1,
    val throttle: Int = -1,
    val maf: Double = -1.0,
    val live: Boolean = false
)

/** حالة مشتركة بين الخدمة والواجهة (بدون Compose) */
object Store {
    @Volatile var obd: ObdData = ObdData()
    @Volatile var obdStatus: String = "غير متصل"

    @Volatile var btConnectedName: String? = null
    @Volatile var btConnectedAddr: String? = null
    @Volatile var btBusy: Boolean = false
    @Volatile var manualDisconnect: Boolean = false

    @Volatile var faultCodes: List<String>? = null

    /** قراءات إضافية من القطعة (حسب ما تدعمه السيارة) وقائمة الحساسات المدعومة */
    @Volatile var pids: Map<String, Double> = emptyMap()
    @Volatile var supported: List<Int> = emptyList()
    @Volatile var supScanned: Boolean = false
}
