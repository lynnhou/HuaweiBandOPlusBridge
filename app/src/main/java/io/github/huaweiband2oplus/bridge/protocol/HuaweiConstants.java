package io.github.huaweiband2oplus.bridge.protocol;

/**
 * Huawei BLE protocol constants derived from Gadgetbridge's HuaweiConstants.
 * Service UUID: 0000FE86, Write: 0000FE01, Read/Notify: 0000FE02
 */
public final class HuaweiConstants {
    private HuaweiConstants() {}

    // BLE Service and Characteristics
    public static final String UUID_SERVICE = "0000fe86-0000-1000-8000-00805f9b34fb";
    public static final String UUID_CHAR_WRITE = "0000fe01-0000-1000-8000-00805f9b34fb";
    public static final String UUID_CHAR_READ = "0000fe02-0000-1000-8000-00805f9b34fb";

    // Packet framing
    public static final int MAGIC = 0x5A;
    public static final int PROTOCOL_VERSION = 0x02;

    // Fragment flags
    public static final int FRAGMENT_SINGLE = 0x00;
    public static final int FRAGMENT_FIRST = 0x01;
    public static final int FRAGMENT_MIDDLE = 0x02;
    public static final int FRAGMENT_LAST = 0x03;

    // Service IDs
    public static final int SERVICE_DEVICE_CONFIG = 0x01;
    public static final int SERVICE_FITNESS_DATA = 0x07;
    public static final int SERVICE_ALARMS = 0x08;
    public static final int SERVICE_WORKOUT = 0x17;
    public static final int SERVICE_MUSIC = 0x25;
    public static final int SERVICE_WATCHFACE = 0x27;    // Watch face management
    public static final int SERVICE_FILE_UPLOAD = 0x28;   // File upload (watchface .bin)

    // DeviceConfig commands (Service 0x01)
    public static final int CMD_LINK_PARAMS = 0x01;
    public static final int CMD_SUPPORTED_SERVICES = 0x02;
    public static final int CMD_SET_TIME = 0x05;
    public static final int CMD_PRODUCT_INFO = 0x07;
    public static final int CMD_BATTERY_LEVEL = 0x08;
    public static final int CMD_AUTH = 0x13;
    public static final int CMD_BOND_PARAMS = 0x0F;
    public static final int CMD_BOND = 0x0E;
    public static final int CMD_GET_DEVICE_STATUS = 0x16;
    public static final int CMD_EXPAND_CAPABILITY = 0x37;

    // FitnessData commands (Service 0x07)
    public static final int CMD_GET_STEP_COUNT = 0x0C;   // MessageCount for steps
    public static final int CMD_GET_STEP_DATA = 0x0B;    // MessageData for steps
    public static final int CMD_GET_SLEEP_COUNT = 0x0D;  // MessageCount for sleep
    public static final int CMD_GET_SLEEP_DATA = 0x0D;   // MessageData for sleep
    public static final int CMD_ENABLE_AUTO_HR = 0x17;   // Enable continuous heart rate
    public static final int CMD_HR_ZONE_CONFIG = 0x13;
    public static final int CMD_RESTING_HR_NOTIFY = 0x23;

    // Watchface commands (Service 0x27)
    public static final int CMD_WF_PARAMS = 0x01;        // Get device watchface params (screen size)
    public static final int CMD_WF_LIST = 0x02;          // Get installed watchfaces list
    public static final int CMD_WF_OPERATION = 0x03;     // Activate (op=1) or delete (op=2)
    public static final int CMD_WF_CONFIRM = 0x05;       // Confirm watchface operation
    public static final int CMD_WF_NAMES = 0x06;         // Get display names

    // File upload commands (Service 0x28)
    public static final int CMD_FILE_INFO = 0x02;        // Send file metadata
    public static final int CMD_FILE_HASH = 0x03;        // Send file hash
    public static final int CMD_FILE_CONSULT = 0x04;     // Get upload params (chunk size)
    public static final int CMD_FILE_NEXT_CHUNK = 0x05;  // Get next chunk size
    public static final int CMD_FILE_CHUNK = 0x06;       // Send file data chunk
    public static final int CMD_FILE_RESULT = 0x07;       // Confirm upload complete

    // Watchface operation values
    public static final int WF_OP_ACTIVATE = 1;
    public static final int WF_OP_DELETE = 2;

    // File types
    public static final int FILE_TYPE_WATCHFACE = 1;
    public static final int FILE_TYPE_MUSIC = 2;
    public static final int FILE_TYPE_BACKGROUND = 3;
    public static final int FILE_TYPE_APP = 6;
    public static final int FILE_TYPE_FW = 7;

    // TLV tags
    public static final int TLV_PROTOCOL_VERSION = 0x01;
    public static final int TLV_FRAGMENT_SIZE = 0x02;
    public static final int TLV_MTU = 0x03;
    public static final int TLV_INTERVAL = 0x04;
    public static final int TLV_AUTH_INFO = 0x05;
    public static final int TLV_DEVICE_SUPPORT_TYPE = 0x07;
    public static final int TLV_AUTH_ALGO = 0x08;
    public static final int TLV_BOND_STATE = 0x09;
    public static final int TLV_ENCRYPT_METHOD = 0x0C;
    public static final int TLV_ENCRYPT_FLAG = 0x7C;
    public static final int TLV_IV = 0x7D;
    public static final int TLV_CIPHERTEXT = 0x7E;
    public static final int TLV_RESULT = 0x81;
    public static final int TLV_COUNT = 0x02;

    // Step data TLV tags
    public static final int TLV_STEP_START_TIME = 0x03;
    public static final int TLV_STEP_CONTAINER = 0x84;
    public static final int TLV_STEP_OFFSET = 0x05;
    public static final int TLV_STEP_DATA = 0x06;
    public static final int TLV_STEP_HEART_RATE = 0x80;
    public static final int TLV_STEP_CALORIES = 0x20;
    public static final int TLV_STEP_DISTANCE = 0x40;
    public static final int TLV_STEP_SPO2 = 0x01;

    // Watchface TLV tags
    public static final int TLV_WF_ID = 0x01;           // Watchface ID (string)
    public static final int TLV_WF_VERSION = 0x02;      // Watchface version (string)
    public static final int TLV_WF_OPERATION = 0x03;    // Operation (1=activate, 2=delete)
    public static final int TLV_WF_RESULT = 0x7F;       // Result code
    public static final int TLV_WF_FILENAME = 0x01;     // File name (string)
    public static final int TLV_WF_FILESIZE = 0x02;     // File size (int32)
    public static final int TLV_WF_FILETYPE = 0x03;     // File type (1=watchface)
    public static final int TLV_WF_NAME = 0x05;         // Watchface display name
    public static final int TLV_WF_SCREEN_WIDTH = 0x04;  // Screen width
    public static final int TLV_WF_SCREEN_HEIGHT = 0x05; // Screen height

    // Auth result
    public static final int RESULT_SUCCESS = 0x0186A0;

    // Device name filter
    public static final String[] BAND_NAME_FILTERS = {
        "huawei band 9",
        "huawei band 8",
        "huawei band 7",
        "huawei band",
    };

    // Default fragment size
    public static final int DEFAULT_FRAGMENT_SIZE = 0xF4; // 244 bytes

    // Encryption methods
    public static final int ENCRYPT_AES_CBC = 0x00;
    public static final int ENCRYPT_AES_GCM = 0x01;
}
