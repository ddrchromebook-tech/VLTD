package com.vltd.automation.data

import com.vltd.automation.model.SelectOption

object VahanConstants {
    // Vahan Parivahan VLTD Portal URLs (verified live: welcome.xhtml returns HTTP 200 OK)
    const val VAHAN_ORIGIN = "https://vahan.parivahan.gov.in"
    const val VAHAN_BASE = "$VAHAN_ORIGIN/vltdmaker/vahan"
    const val VAHAN_HOME_URL = "$VAHAN_BASE/user/retrofitment/retrofitmenthome.xhtml"
    const val VAHAN_ADD_VLTD_URL = "$VAHAN_BASE/user/retrofitment/sldfittingDetails.xhtml"
    const val VAHAN_ACTIVATION_URL = "$VAHAN_BASE/user/retrofitment/vltdactivation.xhtml"
    const val VAHAN_RECEIPT_URL = "$VAHAN_BASE/user/report/fitmentReceipt.xhtml"
    const val VAHAN_UPLOAD_LETTER_URL = "$VAHAN_BASE/user/retrofitment/uploadretrofitmentletter.xhtml"
    const val VAHAN_LOGIN_URL = "$VAHAN_BASE/welcome.xhtml"

    // Session expiry markers detected from live scan (broader sessionExpire matches .xhtml & variants)
    val VAHAN_SESSION_EXPIRED_MARKERS = listOf(
        "welcome.xhtml",
        "sessionExpire",
        "login.xhtml"
    )

    // GPSBull OTA Portal URLs
    const val GPSBULL_ORIGIN = "https://iotportal.gpsbull.com:8443"
    const val GPSBULL_OTA_SEND_URL = "$GPSBULL_ORIGIN/ota/send"
    const val GPSBULL_OTA_REMOTE_URL = "$GPSBULL_ORIGIN/ota/remote"
    const val GPSBULL_OTA_WORKSPACE_URL = "$GPSBULL_ORIGIN/ota"

    // Localhost AIS-140 VLTD Dual-Port TCP Simulator Defaults
    const val DEFAULT_SIM_HOST = "localhost"
    const val DEFAULT_SIM_PRIMARY_PORT = 9031
    const val DEFAULT_SIM_EMERGENCY_PORT = 9032
    const val DEFAULT_SIM_INTERVAL_SEC = 4
    const val DEFAULT_SIM_RTO_CODE = "GJ-16"
    const val DEFAULT_SIM_LATITUDE = 21.705100
    const val DEFAULT_SIM_LONGITUDE = 72.995900
    const val DEFAULT_SIM_VENDOR = "TRAXINA"
    const val DEFAULT_SIM_FIRMWARE = "4.1.01"

    // Fixed / Default Dropdown Codes verified from live Vahan DOM
    const val MAKER_TRIPPLE7BULL_CODE = "150"
    const val MAKER_TRIPPLE7BULL_LABEL = "TRIPPLE7BULL INNOVATIONS PVT LTD"
    const val MODEL_GPSBULL_4G_CODE = "GPSB4GA"
    const val MODEL_GPSBULL_4G_LABEL = "GPSBULL-4G"
    const val PROVIDER_GROWSPACE_CODE = "27"
    const val PROVIDER_GROWSPACE_LABEL = "Growspace"
    const val DEFAULT_VAHAN_STATE_CODE = "GJ"
    const val DEFAULT_VAHAN_STATE_LABEL = "Gujarat"

    // Exact GPSBull Mantine dropdown values (note GPSBull spells Gujarat as "Gujrat")
    const val GPSBULL_CMD_SET_VLTD_ACTIVATION_VALUE = "9"
    const val GPSBULL_CMD_SET_VLTD_ACTIVATION_LABEL = "VLTD Activation"
    const val DEFAULT_GPSBULL_OTA_STATE = "Gujrat"

    // Vahan Indian States & UTs
    val INDIAN_STATES: List<SelectOption> = listOf(
        SelectOption("GJ", "Gujarat"),
        SelectOption("DD", "UT of DNH and DD"),
        SelectOption("MH", "Maharashtra"),
        SelectOption("RJ", "Rajasthan"),
        SelectOption("MP", "Madhya Pradesh"),
        SelectOption("HR", "Haryana"),
        SelectOption("DL", "Delhi"),
        SelectOption("UP", "Uttar Pradesh"),
        SelectOption("KA", "Karnataka"),
        SelectOption("TN", "Tamil Nadu"),
        SelectOption("AP", "Andhra Pradesh"),
        SelectOption("TG", "Telangana"),
        SelectOption("PB", "Punjab"),
        SelectOption("WB", "West Bengal"),
        SelectOption("BR", "Bihar"),
        SelectOption("CG", "Chhattisgarh"),
        SelectOption("GA", "Goa"),
        SelectOption("HP", "Himachal Pradesh"),
        SelectOption("JH", "Jharkhand"),
        SelectOption("JK", "Jammu and Kashmir"),
        SelectOption("KL", "Kerala"),
        SelectOption("OR", "Odisha"),
        SelectOption("UK", "Uttarakhand"),
        SelectOption("AS", "Assam"),
        SelectOption("CH", "Chandigarh"),
        SelectOption("PY", "Puducherry"),
        SelectOption("AR", "Arunachal Pradesh"),
        SelectOption("LA", "Ladakh"),
        SelectOption("ML", "Meghalaya"),
        SelectOption("MN", "Manipur"),
        SelectOption("MZ", "Mizoram"),
        SelectOption("NL", "Nagaland"),
        SelectOption("SK", "Sikkim"),
        SelectOption("TR", "Tripura"),
        SelectOption("AN", "Andaman & Nicobar Island"),
        SelectOption("LD", "Lakshadweep")
    )

    fun findStateLabel(code: String): String =
        INDIAN_STATES.firstOrNull { it.code.equals(code.trim(), ignoreCase = true) }?.label.orEmpty()

    // All 38 Gujarat RTOs verified directly from sldfittingDetails.xhtml (#offCd_input)
    val GUJARAT_RTOS: List<SelectOption> = listOf(
        SelectOption("", "-- Select on Vahan / Pick RTO --"),
        SelectOption("1", "GJ01 - AHMEDABAD"),
        SelectOption("27", "GJ27 - AHMEDABAD EAST"),
        SelectOption("38", "GJ38 - Ahmedabad (Rural), Bawla ARTO"),
        SelectOption("30", "GJ30 - AAHWA"),
        SelectOption("14", "GJ14 - AMRELI"),
        SelectOption("23", "GJ23 - ANAND"),
        SelectOption("8", "GJ08 - BANASKANTHA"),
        SelectOption("19", "GJ19 - BARDOLI"),
        SelectOption("16", "GJ16 - BHARUCH"),
        SelectOption("4", "GJ04 - BHAVNAGAR"),
        SelectOption("33", "GJ33 - BOTAD"),
        SelectOption("34", "GJ34 - CHHOTAUDAIPUR"),
        SelectOption("20", "GJ20 - DAHOD"),
        SelectOption("18", "GJ18 - GANDHINAGAR"),
        SelectOption("10", "GJ10 - JAMNAGAR"),
        SelectOption("11", "GJ11 - JUNAGADH"),
        SelectOption("12", "GJ12 - KACHCHH"),
        SelectOption("39", "GJ39 - KACHCHH EAST"),
        SelectOption("37", "GJ37 - KHAMBHALIYA"),
        SelectOption("7", "GJ07 - KHEDA"),
        SelectOption("35", "GJ35 - LUNAVADA"),
        SelectOption("2", "GJ02 - MEHSANA"),
        SelectOption("31", "GJ31 - MODASA"),
        SelectOption("36", "GJ36 - MORBI"),
        SelectOption("22", "GJ22 - NARMADA"),
        SelectOption("21", "GJ21 - NAVSARI"),
        SelectOption("17", "GJ17 - PANCHMAHAL"),
        SelectOption("24", "GJ24 - PATAN"),
        SelectOption("25", "GJ25 - PORBANDAR"),
        SelectOption("3", "GJ03 - RAJKOT"),
        SelectOption("9", "GJ09 - SABARKANTHA"),
        SelectOption("5", "GJ05 - SURAT"),
        SelectOption("13", "GJ13 - SURENDRANAGAR"),
        SelectOption("26", "GJ26 - TAPI"),
        SelectOption("40", "GJ40 - THARAD"),
        SelectOption("6", "GJ06 - VADODARA"),
        SelectOption("15", "GJ15 - VALSAD"),
        SelectOption("32", "GJ32 - VERAVAL")
    )
}
