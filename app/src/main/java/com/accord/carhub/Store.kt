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

    /** هل السيارة (ECU) ترد؟ وهل أوقف المستخدم القطعة يدوياً؟ */
    @Volatile var obdEcu: Boolean = false
    @Volatile var obdManualOff: Boolean = false

    /** حالة كل قراءة: ok / adapter (القطعة ما تفهم الأمر) / car (السيارة ما تدعمه) / none (مدعوم لكن ما رد) */
    @Volatile var pst: Map<String, String> = emptyMap()

    /** نتيجة آخر «فحص شامل» (JSON) */
    @Volatile var fullJson: String? = null

    /** تعريف القطعة (الاسم والإصدار والبروتوكول ونوع الاتصال) */
    @Volatile var adapterJson: String? = null

    /** نتيجة آخر مسح للأعطال */
    @Volatile var clearJson: String? = null

    /** نتيجة آخر أمر مخصص (قراءة فقط) */
    @Volatile var customJson: String? = null

    /** الأجهزة المتصلة حالياً عبر أي بروفايل (العنوان ← الاسم) */
    @Volatile var btConn: Map<String, String> = emptyMap()
}
