package ru.miacomsoft.step_dor;

import com.sun.jna.*;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.ptr.ShortByReference;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.W32APIOptions;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public class Win32BleGatt implements BleManager.GattTransport {

    // ================== Константы Win32 ==================
    private static final int ERROR_SUCCESS   = 0;
    private static final int ERROR_MORE_DATA = 234;
    private static final int ERROR_NO_MORE_ITEMS = 259;

    private static final int BLUETOOTH_GATT_FLAG_NONE = 0x00000000;
    private static final int CharacteristicValueChanged = 0;

    // ================== JNA структуры ==================

    @Structure.FieldOrder({"Data1", "Data2", "Data3", "Data4"})
    public static class GUID extends Structure {
        public int Data1;
        public short Data2;
        public short Data3;
        public byte[] Data4 = new byte[8];

        public GUID() {}

        public GUID(String uuidStr) {
            UUID u = UUID.fromString(uuidStr);
            long msb = u.getMostSignificantBits();
            long lsb = u.getLeastSignificantBits();
            Data1 = (int) (msb >>> 32);
            Data2 = (short) ((msb >>> 16) & 0xFFFF);
            Data3 = (short) (msb & 0xFFFF);
            for (int i = 0; i < 8; i++) {
                Data4[i] = (byte) ((lsb >>> (8 * (7 - i))) & 0xFF);
            }
        }
    }

    @Structure.FieldOrder({"wYear", "wMonth", "wDayOfWeek", "wDay",
            "wHour", "wMinute", "wSecond", "wMilliseconds"})
    public static class SYSTEMTIME extends Structure {
        public short wYear, wMonth, wDayOfWeek, wDay, wHour, wMinute, wSecond, wMilliseconds;
    }

    @Structure.FieldOrder({"ullLong"})
    public static class BLUETOOTH_ADDRESS extends Structure {
        public long ullLong;

        public String toHexString() {
            StringBuilder sb = new StringBuilder();
            for (int i = 5; i >= 0; i--) {
                sb.append(String.format("%02X", (ullLong >>> (8 * i)) & 0xFF));
                if (i > 0) sb.append(":");
            }
            return sb.toString();
        }
    }

    @Structure.FieldOrder({"dwSize", "fReturnAuthenticated", "fReturnRemembered",
            "fReturnUnknown", "fReturnConnected", "fIssueInquiry",
            "cTimeoutMultiplier", "hRadio"})
    public static class BLUETOOTH_DEVICE_SEARCH_PARAMS extends Structure {
        public int dwSize;
        public int fReturnAuthenticated;
        public int fReturnRemembered;
        public int fReturnUnknown;
        public int fReturnConnected;
        public int fIssueInquiry;
        public byte cTimeoutMultiplier;
        public Pointer hRadio;
    }

    @Structure.FieldOrder({"dwSize", "Address", "ulClassofDevice", "fConnected",
            "fRemembered", "fAuthenticated", "stLastSeen", "stLastUsed", "szName"})
    public static class BLUETOOTH_DEVICE_INFO extends Structure {
        public int dwSize;
        public BLUETOOTH_ADDRESS Address;
        public int ulClassofDevice;
        public int fConnected;
        public int fRemembered;
        public int fAuthenticated;
        public SYSTEMTIME stLastSeen;
        public SYSTEMTIME stLastUsed;
        public char[] szName = new char[248];

        public String getName() {
            int len = 0;
            while (len < szName.length && szName[len] != 0) len++;
            return new String(szName, 0, len);
        }
    }

    @Structure.FieldOrder({"IsShortUuid", "Value"})
    public static class BTH_LE_UUID extends Structure {
        public int IsShortUuid;
        public byte[] Value = new byte[16];

        public boolean matchesGuidBytes(byte[] target) {
            if (IsShortUuid != 0) return false;
            for (int i = 0; i < 16; i++) {
                if (Value[i] != target[i]) return false;
            }
            return true;
        }
    }

    @Structure.FieldOrder({"ServiceUuid", "AttributeHandle"})
    public static class BTH_LE_GATT_SERVICE extends Structure {
        public BTH_LE_UUID ServiceUuid = new BTH_LE_UUID();
        public short AttributeHandle;

        public BTH_LE_GATT_SERVICE() { super(); }

        public BTH_LE_GATT_SERVICE(Pointer p) {
            super(p);
            read();
        }
    }

    @Structure.FieldOrder({"ServiceHandle", "CharacteristicUuid", "AttributeHandle",
            "CharacteristicValueHandle", "IsWritable", "IsReadable",
            "IsBroadcastable", "IsNotify", "IsIndicatable",
            "IsSignedWrite", "IsReliableWrite", "IsWritableAuxiliaries", "Flags"})
    public static class BTH_LE_GATT_CHARACTERISTIC extends Structure {
        public short ServiceHandle;
        public BTH_LE_UUID CharacteristicUuid = new BTH_LE_UUID();
        public short AttributeHandle;
        public short CharacteristicValueHandle;
        public byte IsWritable;
        public byte IsReadable;
        public byte IsBroadcastable;
        public byte IsNotify;
        public byte IsIndicatable;
        public byte IsSignedWrite;
        public byte IsReliableWrite;
        public byte IsWritableAuxiliaries;
        public int Flags;

        public BTH_LE_GATT_CHARACTERISTIC() { super(); }

        public BTH_LE_GATT_CHARACTERISTIC(Pointer p) {
            super(p);
            read();
        }
    }

    // ================== JNA интерфейс ==================

    public interface BluetoothApis extends StdCallLibrary {
        BluetoothApis INSTANCE = Native.load(
                "BluetoothAPIs.dll", BluetoothApis.class, W32APIOptions.DEFAULT_OPTIONS);

        Pointer BluetoothFindFirstDevice(BLUETOOTH_DEVICE_SEARCH_PARAMS searchParams,
                                         BLUETOOTH_DEVICE_INFO deviceInfo);
        boolean BluetoothFindNextDevice(Pointer hFind, BLUETOOTH_DEVICE_INFO deviceInfo);
        boolean BluetoothFindDeviceClose(Pointer hFind);

        int BluetoothGATTGetServices(Pointer hDevice, short servicesBufferCount,
                                     Pointer servicesBuffer, ShortByReference servicesBufferActual,
                                     int flags);

        int BluetoothGATTGetCharacteristics(Pointer hDevice, Pointer service,
                                            short characteristicsBufferCount,
                                            Pointer characteristicsBuffer,
                                            ShortByReference characteristicsBufferActual,
                                            int flags);

        int BluetoothGATTGetCharacteristicValue(Pointer hDevice, Pointer characteristic,
                                                int valueSize, Pointer value,
                                                ShortByReference valueSizeActual, int flags);

        int BluetoothGATTSetCharacteristicValue(Pointer hDevice, Pointer characteristic,
                                                Pointer value, Pointer reliableWriteContext,
                                                int flags);

        int BluetoothGATTRegisterEvent(Pointer hService, int eventType,
                                       Pointer eventParameterIn,
                                       BluetoothGattEventCallback callback,
                                       Pointer callbackContext,
                                       PointerByReference eventHandle, int flags);

        int BluetoothGATTUnregisterEvent(Pointer eventHandle, int flags);
    }

    public interface BluetoothGattEventCallback extends StdCallLibrary.StdCallCallback {
        void invoke(int eventType, Pointer eventOutParameter, Pointer context);
    }

    // ================== Поля класса ==================

    private BleManager.GattCallback callback;
    private final AtomicBoolean connected = new AtomicBoolean(false);

    private Pointer hDevice;
    private BTH_LE_GATT_CHARACTERISTIC telemetryChar;
    private BTH_LE_GATT_CHARACTERISTIC configChar;
    private Pointer eventHandle;
    private BluetoothGattEventCallback eventCallbackRef;

    /** Имя найденного устройства (используется в connect(), чтобы не терять ссылку). */
    private String foundName0 = null;

    // ================== GattTransport ==================

    @Override
    public void setCallback(BleManager.GattCallback cb) {
        this.callback = cb;
    }

    @Override
    public void connect() throws Exception {
        // 1. Пытаемся найти устройство (2 попытки: ~5 c, затем ~10 c)
        foundName0 = null;
        Pointer hFind = null;
        int lastErr = 0;

        for (int attempt = 0; attempt < 2 && hFind == null; attempt++) {
            int timeoutMult = (attempt == 0) ? 4 : 8;
            hFind = findTargetDevice(timeoutMult);
            if (hFind == null) {
                lastErr = Native.getLastError();
                System.out.println("[BLE] Попытка " + (attempt + 1)
                        + " не удалась, err=" + lastErr);
            }
        }

        if (hFind == null) {
            // Диагностика: что видит Windows
            System.out.println("===== Список видимых Bluetooth-устройств =====");
            scanAndPrint();
            System.out.println("=============================================");

            if (lastErr == ERROR_NO_MORE_ITEMS) {
                throw new Exception(
                        "Устройства " + BleManager.DEVICE_PREFIX + "* не найдено (err=259).\n" +
                                "1) Убедитесь, что ESP32 включён и рекламируется (видно с телефона).\n" +
                                "2) Один раз сопрягите его в «Параметры → Bluetooth и устройства» Windows.\n" +
                                "3) Проверьте, что адаптер Bluetooth включён и служба bthserv работает."
                );
            }
            throw new Exception("BluetoothFindFirstDevice failed, error=" + lastErr);
        }

        if (foundName0 == null) {
            BluetoothApis.INSTANCE.BluetoothFindDeviceClose(hFind);
            throw new Exception("Найден дескриптор устройства без имени " + BleManager.DEVICE_PREFIX + "*");
        }

        this.hDevice = hFind;
        System.out.println("[BLE] Найдено устройство: " + foundName0);

        // 2. Ищем сервис по UUID
        BTH_LE_GATT_SERVICE service = findService(BleManager.SERVICE_UUID);
        if (service == null) {
            throw new Exception("Сервис " + BleManager.SERVICE_UUID + " не найден");
        }
        System.out.println("[BLE] Сервис найден, AttributeHandle=" + (service.AttributeHandle & 0xFFFF));

        // 3. Получаем характеристики сервиса
        List<BTH_LE_GATT_CHARACTERISTIC> chars = getCharacteristics(service);
        byte[] telemetryGuid = uuidToGuidBytes(BleManager.TELEMETRY_UUID);
        byte[] configGuid    = uuidToGuidBytes(BleManager.CONFIG_UUID);

        for (BTH_LE_GATT_CHARACTERISTIC ch : chars) {
            if (ch.CharacteristicUuid.matchesGuidBytes(telemetryGuid)) telemetryChar = ch;
            else if (ch.CharacteristicUuid.matchesGuidBytes(configGuid)) configChar = ch;
        }

        if (telemetryChar == null) throw new Exception("Характеристика телеметрии не найдена");
        if (configChar    == null) throw new Exception("Характеристика настроек не найдена");

        System.out.println("[BLE] telemetryChar handle=" + (telemetryChar.AttributeHandle & 0xFFFF));
        System.out.println("[BLE] configChar    handle=" + (configChar.AttributeHandle & 0xFFFF));

        // 4. Подписка на Notify
        subscribeTelemetry();

        connected.set(true);
        if (callback != null) callback.onConnected(foundName0);
    }

    // ================== Поиск устройства ==================

    /**
     * Ищет устройство с префиксом Wind_Sensor*.
     * При успехе возвращает hFind (используется как hDevice и закрывается в disconnect()).
     * При неудаче возвращает null (последняя ошибка — Native.getLastError()).
     */
    private Pointer findTargetDevice(int timeoutMultiplier) {
        BLUETOOTH_DEVICE_SEARCH_PARAMS sp = new BLUETOOTH_DEVICE_SEARCH_PARAMS();
        sp.dwSize = sp.size();
        sp.fReturnAuthenticated = 1;
        sp.fReturnRemembered = 1;
        sp.fReturnUnknown = 1;
        sp.fReturnConnected = 1;
        sp.fIssueInquiry = 0;              // ВАЖНО: без нового inquiry — берём уже известные Windows
        sp.cTimeoutMultiplier = (byte) timeoutMultiplier;
        sp.hRadio = null;
        sp.write();

        BLUETOOTH_DEVICE_INFO info = new BLUETOOTH_DEVICE_INFO();
        info.dwSize = info.size();
        info.write();

        Pointer hFind = BluetoothApis.INSTANCE.BluetoothFindFirstDevice(sp, info);
        if (hFind == null) {
            int err = Native.getLastError();
            System.out.println("[BLE] BluetoothFindFirstDevice (no inquiry) err=" + err);
            // Попробуем ещё раз с inquiry — вдруг ESP32 сейчас рекламируется
            sp.fIssueInquiry = 1;
            sp.cTimeoutMultiplier = (byte) 8;
            sp.write();
            hFind = BluetoothApis.INSTANCE.BluetoothFindFirstDevice(sp, info);
            if (hFind == null) return null;
        }

        try {
            do {
                info.read();
                String name = info.getName();
                System.out.println("[BLE] Видно: " + info.Address.toHexString() + "  " + name);
                if (name != null && name.startsWith(BleManager.DEVICE_PREFIX)) {
                    foundName0 = name;
                    return hFind;
                }
            } while (BluetoothApis.INSTANCE.BluetoothFindNextDevice(hFind, info));
        } catch (Throwable t) {
            BluetoothApis.INSTANCE.BluetoothFindDeviceClose(hFind);
            throw new RuntimeException("Ошибка перебора устройств: " + t.getMessage(), t);
        }

        BluetoothApis.INSTANCE.BluetoothFindDeviceClose(hFind);
        return null;
    }


    // ================== Остальные методы (без изменений) ==================

    @Override
    public void disconnect() {
        connected.set(false);

        try {
            if (eventHandle != null) {
                BluetoothApis.INSTANCE.BluetoothGATTUnregisterEvent(eventHandle, 0);
                eventHandle = null;
            }
        } catch (Throwable ignored) {}

        try {
            if (hDevice != null) {
                BluetoothApis.INSTANCE.BluetoothFindDeviceClose(hDevice);
                hDevice = null;
            }
        } catch (Throwable ignored) {}

        telemetryChar = null;
        configChar = null;

        if (callback != null) callback.onDisconnected("manual");
    }

    @Override
    public boolean isConnected() {
        return connected.get();
    }

    @Override
    public String readConfig() throws Exception {
        if (configChar == null) throw new Exception("configChar не инициализирована");

        int bufSize = 128;
        Memory valueMem = new Memory(bufSize);
        ShortByReference actualRef = new ShortByReference((short) bufSize);

        configChar.write();
        int rc = BluetoothApis.INSTANCE.BluetoothGATTGetCharacteristicValue(
                hDevice,
                configChar.getPointer(),
                bufSize,
                valueMem,
                actualRef,
                BLUETOOTH_GATT_FLAG_NONE
        );
        if (rc != ERROR_SUCCESS) {
            throw new Exception("BluetoothGATTGetCharacteristicValue failed, rc=" + rc);
        }

        int dataSize = valueMem.getInt(0);
        int readLen = Math.min(dataSize, bufSize - 4);
        byte[] data = valueMem.getByteArray(4, readLen);
        return new String(data, StandardCharsets.UTF_8);
    }

    @Override
    public void writeConfig(String command) throws Exception {
        if (configChar == null) throw new Exception("configChar не инициализирована");

        byte[] data = command.getBytes(StandardCharsets.UTF_8);
        Memory valueMem = new Memory(4 + data.length);
        valueMem.setInt(0, data.length);
        valueMem.write(4, data, 0, data.length);

        configChar.write();
        int rc = BluetoothApis.INSTANCE.BluetoothGATTSetCharacteristicValue(
                hDevice,
                configChar.getPointer(),
                valueMem,
                null,
                BLUETOOTH_GATT_FLAG_NONE
        );
        if (rc != ERROR_SUCCESS) {
            throw new Exception("BluetoothGATTSetCharacteristicValue failed, rc=" + rc);
        }
    }

    // ================== Внутренние helpers ==================

    private BTH_LE_GATT_SERVICE findService(String uuidStr) {
        int structSize = new BTH_LE_GATT_SERVICE().size();

        ShortByReference countRef = new ShortByReference((short) 0);
        int rc = BluetoothApis.INSTANCE.BluetoothGATTGetServices(
                hDevice, (short) 0, null, countRef, BLUETOOTH_GATT_FLAG_NONE);
        if (rc != ERROR_SUCCESS && rc != ERROR_MORE_DATA) {
            throw new RuntimeException("BluetoothGATTGetServices(count) failed, rc=" + rc);
        }
        short count = countRef.getValue();
        if (count <= 0) return null;

        Memory buf = new Memory((long) count * structSize);
        ShortByReference actualRef = new ShortByReference(count);
        rc = BluetoothApis.INSTANCE.BluetoothGATTGetServices(
                hDevice, count, buf, actualRef, BLUETOOTH_GATT_FLAG_NONE);
        if (rc != ERROR_SUCCESS) {
            throw new RuntimeException("BluetoothGATTGetServices(data) failed, rc=" + rc);
        }

        int actual = actualRef.getValue();
        byte[] target = uuidToGuidBytes(uuidStr);

        for (int i = 0; i < actual; i++) {
            Pointer p = buf.share((long) i * structSize);
            BTH_LE_GATT_SERVICE svc = new BTH_LE_GATT_SERVICE(p);
            if (svc.ServiceUuid.matchesGuidBytes(target)) {
                BTH_LE_GATT_SERVICE result = new BTH_LE_GATT_SERVICE();
                result.ServiceUuid.IsShortUuid = svc.ServiceUuid.IsShortUuid;
                System.arraycopy(svc.ServiceUuid.Value, 0, result.ServiceUuid.Value, 0, 16);
                result.AttributeHandle = svc.AttributeHandle;
                return result;
            }
        }
        return null;
    }

    private List<BTH_LE_GATT_CHARACTERISTIC> getCharacteristics(BTH_LE_GATT_SERVICE service) {
        int structSize = new BTH_LE_GATT_CHARACTERISTIC().size();

        ShortByReference countRef = new ShortByReference((short) 0);
        service.write();
        int rc = BluetoothApis.INSTANCE.BluetoothGATTGetCharacteristics(
                hDevice, service.getPointer(), (short) 0, null, countRef,
                BLUETOOTH_GATT_FLAG_NONE);
        if (rc != ERROR_SUCCESS && rc != ERROR_MORE_DATA) {
            throw new RuntimeException("BluetoothGATTGetCharacteristics(count) failed, rc=" + rc);
        }
        short count = countRef.getValue();
        List<BTH_LE_GATT_CHARACTERISTIC> result = new ArrayList<>();
        if (count <= 0) return result;

        Memory buf = new Memory((long) count * structSize);
        ShortByReference actualRef = new ShortByReference(count);
        service.write();
        rc = BluetoothApis.INSTANCE.BluetoothGATTGetCharacteristics(
                hDevice, service.getPointer(), count, buf, actualRef,
                BLUETOOTH_GATT_FLAG_NONE);
        if (rc != ERROR_SUCCESS) {
            throw new RuntimeException("BluetoothGATTGetCharacteristics(data) failed, rc=" + rc);
        }

        int actual = actualRef.getValue();
        for (int i = 0; i < actual; i++) {
            Pointer p = buf.share((long) i * structSize);
            BTH_LE_GATT_CHARACTERISTIC ch = new BTH_LE_GATT_CHARACTERISTIC(p);

            BTH_LE_GATT_CHARACTERISTIC copy = new BTH_LE_GATT_CHARACTERISTIC();
            copy.ServiceHandle = ch.ServiceHandle;
            copy.CharacteristicUuid.IsShortUuid = ch.CharacteristicUuid.IsShortUuid;
            System.arraycopy(ch.CharacteristicUuid.Value, 0, copy.CharacteristicUuid.Value, 0, 16);
            copy.AttributeHandle = ch.AttributeHandle;
            copy.CharacteristicValueHandle = ch.CharacteristicValueHandle;
            copy.IsWritable = ch.IsWritable;
            copy.IsReadable = ch.IsReadable;
            copy.IsNotify = ch.IsNotify;
            copy.IsIndicatable = ch.IsIndicatable;
            copy.Flags = ch.Flags;
            result.add(copy);
        }
        return result;
    }

    private void subscribeTelemetry() {
        eventCallbackRef = (eventType, eventOutParameter, context) -> {
            try {
                int dataSize = eventOutParameter.getShort(2);
                Pointer charValPtr = eventOutParameter.getPointer(8);

                int realSize = charValPtr.getInt(0);
                byte[] data = charValPtr.getByteArray(4, Math.min(realSize, Math.max(dataSize, 0)));

                if (callback != null) callback.onNotification(data);
            } catch (Throwable t) {
                if (callback != null) callback.onError("event callback: " + t.getMessage());
            }
        };

        Memory handleMem = new Memory(2);
        handleMem.setShort(0, telemetryChar.AttributeHandle);

        PointerByReference eventHandleRef = new PointerByReference();
        telemetryChar.write();
        int rc = BluetoothApis.INSTANCE.BluetoothGATTRegisterEvent(
                hDevice,
                CharacteristicValueChanged,
                handleMem,
                eventCallbackRef,
                null,
                eventHandleRef,
                BLUETOOTH_GATT_FLAG_NONE
        );
        if (rc != ERROR_SUCCESS) {
            throw new RuntimeException("BluetoothGATTRegisterEvent failed, rc=" + rc);
        }
        eventHandle = eventHandleRef.getValue();
        System.out.println("[BLE] Notify-подписка активна");
    }

    // ================== Утилиты ==================

    private static byte[] uuidToGuidBytes(String uuidStr) {
        GUID g = new GUID(uuidStr);
        byte[] b = new byte[16];
        b[0] = (byte) (g.Data1 & 0xFF);
        b[1] = (byte) ((g.Data1 >> 8) & 0xFF);
        b[2] = (byte) ((g.Data1 >> 16) & 0xFF);
        b[3] = (byte) ((g.Data1 >> 24) & 0xFF);
        b[4] = (byte) (g.Data2 & 0xFF);
        b[5] = (byte) ((g.Data2 >> 8) & 0xFF);
        b[6] = (byte) (g.Data3 & 0xFF);
        b[7] = (byte) ((g.Data3 >> 8) & 0xFF);
        System.arraycopy(g.Data4, 0, b, 8, 8);
        return b;
    }

    public static void scanAndPrint() {
        BLUETOOTH_DEVICE_SEARCH_PARAMS sp = new BLUETOOTH_DEVICE_SEARCH_PARAMS();
        sp.dwSize = sp.size();
        sp.fReturnAuthenticated = 1;
        sp.fReturnRemembered = 1;
        sp.fReturnUnknown = 1;
        sp.fReturnConnected = 1;
        sp.fIssueInquiry = 0;              // без inquiry — просто перечислить известные
        sp.cTimeoutMultiplier = 4;
        sp.hRadio = null;
        sp.write();

        BLUETOOTH_DEVICE_INFO info = new BLUETOOTH_DEVICE_INFO();
        info.dwSize = info.size();
        info.write();

        Pointer hFind = BluetoothApis.INSTANCE.BluetoothFindFirstDevice(sp, info);
        if (hFind == null) {
            System.out.println("Список пуст (err=" + Native.getLastError() + ")");
            return;
        }
        try {
            do {
                info.read();
                System.out.println("  " + info.Address.toHexString()
                        + "  " + info.getName());
            } while (BluetoothApis.INSTANCE.BluetoothFindNextDevice(hFind, info));
        } finally {
            BluetoothApis.INSTANCE.BluetoothFindDeviceClose(hFind);
        }
    }
}