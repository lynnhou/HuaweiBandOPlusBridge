package io.github.huaweiband2oplus.bridge.protocol;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Huawei Band watch face manager.
 * Uploads .hwtzip files and activates watch faces via BLE protocol.
 *
 * Based on Gadgetbridge's Watchface.java, FileUpload.java, HuaweiWatchfaceManager (AGPL-3.0).
 */
public class HuaweiWatchfaceManager {
    private static final String TAG = "WatchfaceManager";

    public interface WatchfaceCallback {
        void onProgress(String message);
        void onComplete(boolean success, String message);
        void onWatchfaceList(List<WatchfaceInfo> list);
    }

    public static class WatchfaceInfo {
        public String id;
        public String version;
        public String name;
        public boolean active;

        public WatchfaceInfo(String id, String version, String name, boolean active) {
            this.id = id;
            this.version = version;
            this.name = name;
            this.active = active;
        }
    }

    private final HuaweiBleClient bleClient;
    private final WatchfaceCallback callback;
    private int chunkSize = 200; // Default chunk size for file upload
    private boolean encryptEnabled = true;

    public HuaweiWatchfaceManager(HuaweiBleClient bleClient, WatchfaceCallback callback) {
        this.bleClient = bleClient;
        this.callback = callback;
    }

    /**
     * Get device watchface params (screen size, max version).
     */
    public void getWatchfaceParams() {
        byte[] tlv = HuaweiPacket.buildTLV(new int[][] {
            {0x01, 0x01},
        });
        bleClient.writePacket(HuaweiPacket.build(
                HuaweiConstants.SERVICE_WATCHFACE, HuaweiConstants.CMD_WF_PARAMS, tlv));
    }

    /**
     * Get installed watchface list.
     */
    public void getWatchfaceList() {
        byte[] tlv = HuaweiPacket.buildTLV(new int[][] {
            {0x01, 0x01},
        });
        bleClient.writePacket(HuaweiPacket.build(
                HuaweiConstants.SERVICE_WATCHFACE, HuaweiConstants.CMD_WF_LIST, tlv));
    }

    /**
     * Activate a watchface by ID.
     */
    public void activateWatchface(String watchfaceId, String version) {
        byte[] tlv = buildWatchfaceOperationTLV(watchfaceId, version, HuaweiConstants.WF_OP_ACTIVATE);
        bleClient.writePacket(HuaweiPacket.build(
                HuaweiConstants.SERVICE_WATCHFACE, HuaweiConstants.CMD_WF_OPERATION, tlv));
        // Confirm after activation
        byte[] confirmTlv = buildWatchfaceConfirmTLV(watchfaceId, version);
        bleClient.writePacket(HuaweiPacket.build(
                HuaweiConstants.SERVICE_WATCHFACE, HuaweiConstants.CMD_WF_CONFIRM, confirmTlv));
    }

    /**
     * Delete a watchface by ID.
     */
    public void deleteWatchface(String watchfaceId, String version) {
        byte[] tlv = buildWatchfaceOperationTLV(watchfaceId, version, HuaweiConstants.WF_OP_DELETE);
        bleClient.writePacket(HuaweiPacket.build(
                HuaweiConstants.SERVICE_WATCHFACE, HuaweiConstants.CMD_WF_OPERATION, tlv));
    }

    /**
     * Upload and install a watchface from .hwtzip file.
     * Flow: FileInfo → Hash → Consult → Chunks → Result → Activate → Confirm
     */
    public void installWatchface(File hwtzipFile) {
        new Thread(() -> {
            try {
                // Parse .hwtzip (ZIP containing description.xml + watchface.bin)
                WatchfaceFile wfFile = parseHwtzip(hwtzipFile);
                if (wfFile == null) {
                    callback.onComplete(false, "Failed to parse .hwtzip file");
                    return;
                }

                callback.onProgress("Uploading watchface: " + wfFile.displayName);

                // Step 1: Send file info
                sendFileInfo(wfFile);

                // Step 2: Send file hash
                sendFileHash(wfFile);

                // Step 3: Consult upload params (get chunk size)
                consultUpload();

                // Step 4: Send file chunks
                sendFileChunks(wfFile);

                // Step 5: Confirm upload result
                sendUploadResult();

                callback.onProgress("Activating watchface...");

                // Step 6: Activate watchface
                activateWatchface(wfFile.id, wfFile.version);

                callback.onComplete(true, "Watchface installed: " + wfFile.displayName);
            } catch (Exception e) {
                Log.e(TAG, "Install failed", e);
                callback.onComplete(false, "Install failed: " + e.getMessage());
            }
        }).start();
    }

    private static class WatchfaceFile {
        String id;
        String version;
        String displayName;
        byte[] binaryData;
        long fileSize;
    }

    /**
     * Parse .hwtzip file (ZIP archive).
     */
    private WatchfaceFile parseHwtzip(File file) throws IOException {
        WatchfaceFile wf = new WatchfaceFile();
        wf.fileSize = file.length();

        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(file))) {
            ZipEntry entry;
            ByteArrayOutputStream binData = null;
            String binName = null;

            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().toLowerCase();
                if (name.endsWith("description.xml")) {
                    // Parse description.xml for metadata
                    byte[] xml = readEntry(zis);
                    wf.id = extractXmlValue(xml, "id");
                    wf.version = extractXmlValue(xml, "version");
                    wf.displayName = extractXmlValue(xml, "title");
                    if (wf.displayName == null) wf.displayName = wf.id;
                } else if (name.contains("watchface.bin")) {
                    binData = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int len;
                    while ((len = zis.read(buf)) > 0) {
                        binData.write(buf, 0, len);
                    }
                    wf.binaryData = binData.toByteArray();
                    binName = entry.getName();
                }
            }
        }

        if (wf.binaryData == null) {
            throw new IOException("No watchface.bin found in .hwtzip");
        }
        if (wf.id == null) wf.id = String.valueOf(Math.abs(file.hashCode()));
        if (wf.version == null) wf.version = "1.0.0";

        return wf;
    }

    private byte[] readEntry(ZipInputStream zis) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int len;
        while ((len = zis.read(buf)) > 0) {
            bos.write(buf, 0, len);
        }
        return bos.toByteArray();
    }

    private String extractXmlValue(byte[] xml, String tag) {
        String s = new String(xml);
        int start = s.indexOf("<" + tag + ">");
        if (start < 0) return null;
        start += tag.length() + 2;
        int end = s.indexOf("</" + tag + ">", start);
        if (end < 0) return null;
        return s.substring(start, end).trim();
    }

    private void sendFileInfo(WatchfaceFile wf) {
        // Build TLV: filename, size, type=1(watchface), name, version
        byte[] nameBytes = wf.id.getBytes();
        byte[] verBytes = wf.version.getBytes();
        byte[] dispNameBytes = (wf.displayName != null ? wf.displayName : wf.id).getBytes();

        ByteArrayOutputStream tlv = new ByteArrayOutputStream();
        writeTLV(tlv, HuaweiConstants.TLV_WF_FILENAME, nameBytes);
        writeTLV(tlv, HuaweiConstants.TLV_WF_FILESIZE, intToBytes((int) wf.fileSize));
        writeTLV(tlv, HuaweiConstants.TLV_WF_FILETYPE, new byte[]{HuaweiConstants.FILE_TYPE_WATCHFACE});
        writeTLV(tlv, HuaweiConstants.TLV_WF_NAME, dispNameBytes);
        writeTLV(tlv, HuaweiConstants.TLV_WF_VERSION, verBytes);

        byte[] tlvArr = tlv.toByteArray();
        bleClient.writePacket(HuaweiPacket.build(
                HuaweiConstants.SERVICE_FILE_UPLOAD, HuaweiConstants.CMD_FILE_INFO, tlvArr));
    }

    private void sendFileHash(WatchfaceFile wf) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] hash = sha.digest(wf.binaryData);
            bleClient.writePacket(HuaweiPacket.build(
                    HuaweiConstants.SERVICE_FILE_UPLOAD, HuaweiConstants.CMD_FILE_HASH, hash));
        } catch (Exception e) {
            Log.e(TAG, "Hash failed", e);
        }
    }

    private void consultUpload() {
        byte[] tlv = HuaweiPacket.buildTLV(new int[][] {
            {0x01, 0x01},
        });
        bleClient.writePacket(HuaweiPacket.build(
                HuaweiConstants.SERVICE_FILE_UPLOAD, HuaweiConstants.CMD_FILE_CONSULT, tlv));
        // Response will contain chunk size and encryption flag
    }

    private void sendFileChunks(WatchfaceFile wf) throws IOException {
        byte[] data = wf.binaryData;
        int offset = 0;
        while (offset < data.length) {
            int len = Math.min(chunkSize, data.length - offset);
            byte[] chunk = new byte[len];
            System.arraycopy(data, offset, chunk, 0, len);

            ByteArrayOutputStream tlv = new ByteArrayOutputStream();
            writeTLV(tlv, 0x01, chunk); // Data tag
            byte[] tlvArr = tlv.toByteArray();
            bleClient.writePacket(HuaweiPacket.build(
                    HuaweiConstants.SERVICE_FILE_UPLOAD, HuaweiConstants.CMD_FILE_CHUNK, tlvArr));

            callback.onProgress("Uploading: " + (offset + len) + "/" + data.length + " bytes");
            offset += len;

            // Wait for next chunk params response
            try { Thread.sleep(100); } catch (InterruptedException ignored) {}
        }
    }

    private void sendUploadResult() {
        byte[] tlv = HuaweiPacket.buildTLV(new int[][] {
            {0x01, 0x01},
        });
        bleClient.writePacket(HuaweiPacket.build(
                HuaweiConstants.SERVICE_FILE_UPLOAD, HuaweiConstants.CMD_FILE_RESULT, tlv));
    }

    private byte[] buildWatchfaceOperationTLV(String id, String version, int operation) {
        ByteArrayOutputStream tlv = new ByteArrayOutputStream();
        writeTLV(tlv, HuaweiConstants.TLV_WF_ID, id.getBytes());
        writeTLV(tlv, HuaweiConstants.TLV_WF_VERSION, version.getBytes());
        writeTLV(tlv, HuaweiConstants.TLV_WF_OPERATION, new byte[]{(byte) operation});
        return tlv.toByteArray();
    }

    private byte[] buildWatchfaceConfirmTLV(String id, String version) {
        ByteArrayOutputStream tlv = new ByteArrayOutputStream();
        writeTLV(tlv, HuaweiConstants.TLV_WF_ID, id.getBytes());
        writeTLV(tlv, HuaweiConstants.TLV_WF_VERSION, version.getBytes());
        return tlv.toByteArray();
    }

    private static void writeTLV(ByteArrayOutputStream out, int tag, byte[] value) {
        out.write(tag);
        out.write(value.length & 0xFF);
        out.write((value.length >> 8) & 0xFF);
        out.write(value, 0, value.length);
    }

    private static byte[] intToBytes(int value) {
        return new byte[]{
                (byte) (value & 0xFF),
                (byte) ((value >> 8) & 0xFF),
                (byte) ((value >> 16) & 0xFF),
                (byte) ((value >> 24) & 0xFF)
        };
    }
}
