package com.stradaos.launcher;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Transporte BLE (GATT) para adaptadores ELM327 de bajo consumo.
 *
 * No fija ningún UUID de servicio: localiza el par de características de
 * "notificación" (salida del adaptador) y "escritura" (entrada) recorriendo los
 * servicios que el propio adaptador anuncia, y deja en el log la lista completa
 * para poder verificarla. Expone InputStream/OutputStream, así que Elm.java sigue
 * usando exactamente el mismo protocolo (ATZ, ATSP0, 0100, etc.).
 *
 * Requiere API >= 18 (BluetoothGatt). Solo debe instanciarse en ese caso.
 */
final class BleElmTransport implements Closeable {

    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    /** Carga máxima por escritura con MTU por defecto (23 - 3 bytes de cabecera). */
    static final int CHUNK = 20;
    static final long CONNECT_MS = 15000;
    static final long OP_MS = 4000;
    static final int MAX_WRITE_RETRIES = 5;

    private static final int PROP_NOTIFY = BluetoothGattCharacteristic.PROPERTY_NOTIFY;
    private static final int PROP_INDICATE = BluetoothGattCharacteristic.PROPERTY_INDICATE;
    private static final int PROP_WRITE = BluetoothGattCharacteristic.PROPERTY_WRITE;
    private static final int PROP_WRITE_NR = BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE;

    private final Context ctx;
    private final RxBuffer rx = new RxBuffer();
    private final Semaphore connectSem = new Semaphore(0);
    private final Semaphore servicesSem = new Semaphore(0);
    private final Semaphore descSem = new Semaphore(0);
    private final Semaphore writeSem = new Semaphore(0);

    private volatile BluetoothGatt gatt;
    private volatile boolean connected;
    private volatile boolean closed;
    /** Último código GATT recibido; las operaciones se hacen en serie, así que basta uno. */
    private volatile int status;

    private BluetoothGattCharacteristic notifyChar;
    private BluetoothGattCharacteristic writeChar;
    private boolean writeNoResponse;

    BleElmTransport(Context ctx) {
        this.ctx = ctx;
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int st, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                status = st;
                connected = st == BluetoothGatt.GATT_SUCCESS;
                connectSem.release();
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                status = st;
                connected = false;
                rx.fail("El adaptador BLE se desconectó");
                releaseAll();
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int st) {
            status = st;
            servicesSem.release();
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int st) {
            status = st;
            descSem.release();
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int st) {
            status = st;
            writeSem.release();
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            if (v != null && v.length > 0) {
                rx.append(v);
            }
        }
    };

    /** Conecta, descubre servicios y activa las notificaciones. Bloqueante: llamar desde el hilo OBD. */
    void connect(BluetoothDevice device) throws IOException {
        BluetoothGatt g;
        try {
            g = Build.VERSION.SDK_INT >= 23
                    ? device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE)
                    : device.connectGatt(ctx, false, callback);
        } catch (SecurityException e) {
            throw new IOException("Falta el permiso de Bluetooth: " + e.getMessage());
        }
        if (g == null) {
            throw new IOException("Android no abrió el canal BLE");
        }
        gatt = g;

        await(connectSem, CONNECT_MS, "El adaptador BLE no respondió");
        if (!connected) {
            throw new IOException("BLE: conexión rechazada (GATT " + status + ")");
        }

        if (!g.discoverServices()) {
            throw new IOException("BLE: no pude pedir los servicios");
        }
        await(servicesSem, OP_MS, "BLE: sin lista de servicios");
        if (status != BluetoothGatt.GATT_SUCCESS) {
            throw new IOException("BLE: error al leer servicios (" + status + ")");
        }

        pickChannel(g.getServices());

        if (!g.setCharacteristicNotification(notifyChar, true)) {
            throw new IOException("BLE: no pude activar las notificaciones");
        }
        BluetoothGattDescriptor cccd = notifyChar.getDescriptor(CCCD);
        if (cccd != null) {
            boolean indicate = (notifyChar.getProperties() & PROP_NOTIFY) == 0;
            cccd.setValue(indicate
                    ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            if (!g.writeDescriptor(cccd)) {
                throw new IOException("BLE: no pude pedir las notificaciones");
            }
            await(descSem, OP_MS, "BLE: el adaptador no aceptó las notificaciones");
            if (status != BluetoothGatt.GATT_SUCCESS) {
                throw new IOException("BLE: error al activar notificaciones (" + status + ")");
            }
        } else {
            Obd.log("BLE: el canal no tiene descriptor CCCD; se usa sin él");
        }

        sleep(300); // deja que el adaptador termine de preparar el canal
        Obd.log("BLE: canal listo (escritura " + (writeNoResponse ? "sin respuesta" : "con respuesta") + ")");
    }

    /** Elige el canal serie: una característica con notify/indicate y otra con write. */
    private void pickChannel(List<BluetoothGattService> services) throws IOException {
        if (services == null) {
            throw new IOException("BLE: el adaptador no anuncia servicios");
        }
        for (BluetoothGattService s : services) {
            String sid = String.valueOf(s.getUuid());
            if (sid.startsWith("00001800") || sid.startsWith("00001801")) {
                continue; // servicios GAP/GATT estándar, nunca son el canal ELM
            }
            BluetoothGattCharacteristic n = null;
            BluetoothGattCharacteristic w = null;
            for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                int p = c.getProperties();
                Obd.log("BLE servicio " + sid + " caract " + c.getUuid() + " props=0x" + Integer.toHexString(p));
                if (n == null && (p & (PROP_NOTIFY | PROP_INDICATE)) != 0) {
                    n = c;
                }
                if (w == null && (p & (PROP_WRITE | PROP_WRITE_NR)) != 0) {
                    w = c;
                }
            }
            if (n != null && w != null) {
                notifyChar = n;
                writeChar = w;
                writeNoResponse = (w.getProperties() & PROP_WRITE) == 0;
                return;
            }
        }
        throw new IOException("BLE: no encontré un canal de lectura y escritura en el adaptador");
    }

    /** Envía bytes en trozos de CHUNK, esperando confirmación de cada uno. */
    private void send(byte[] data, int off, int len) throws IOException {
        int end = off + len;
        for (int pos = off; pos < end; pos += CHUNK) {
            int n = Math.min(CHUNK, end - pos);
            writeOne(Arrays.copyOfRange(data, pos, pos + n));
        }
    }

    private void writeOne(byte[] part) throws IOException {
        BluetoothGatt g = gatt;
        if (closed || g == null || writeChar == null || !connected) {
            throw new IOException("Sin conexión BLE");
        }
        writeChar.setWriteType(writeNoResponse
                ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        writeChar.setValue(part);

        boolean queued = false;
        for (int t = 0; t < MAX_WRITE_RETRIES && !queued; t++) {
            queued = g.writeCharacteristic(writeChar);
            if (!queued) {
                sleep(40); // Android rechaza escribir mientras hay otra operación pendiente
            }
        }
        if (!queued) {
            throw new IOException("BLE: el adaptador está ocupado");
        }
        await(writeSem, OP_MS, "BLE: el adaptador no confirmó la escritura");
        if (!connected) {
            throw new IOException("BLE: desconectado durante la escritura");
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            throw new IOException("BLE: error de escritura (" + status + ")");
        }
        if (writeNoResponse) {
            sleep(15); // los clones baratos pierden datos si les llega todo de golpe
        }
    }

    /** Flujo de entrada para Elm: available() no bloquea, read() espera hasta OP_MS. */
    InputStream input() {
        return new InputStream() {
            @Override
            public int available() {
                return rx.available();
            }

            @Override
            public int read() throws IOException {
                return rx.read(OP_MS);
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) {
                    return 0;
                }
                return rx.readInto(b, off, len, OP_MS);
            }

            @Override
            public void close() {
                BleElmTransport.this.close();
            }
        };
    }

    /** Flujo de salida para Elm: cada write() se trocea y se confirma. */
    OutputStream output() {
        return new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                send(new byte[]{(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                send(b, off, len);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
                BleElmTransport.this.close();
            }
        };
    }

    @Override
    public void close() {
        closed = true;
        rx.fail("Conexión BLE cerrada");
        BluetoothGatt g = gatt;
        gatt = null;
        if (g != null) {
            try {
                g.disconnect();
            } catch (Throwable ignored) {
            }
            try {
                g.close();
            } catch (Throwable ignored) {
            }
        }
        releaseAll();
    }

    private void releaseAll() {
        connectSem.release();
        servicesSem.release();
        descSem.release();
        writeSem.release();
    }

    private static void await(Semaphore s, long ms, String what) throws IOException {
        try {
            if (!s.tryAcquire(ms, TimeUnit.MILLISECONDS)) {
                throw new IOException(what + " (tiempo agotado)");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrumpido");
        }
    }

    private static void sleep(long ms) throws IOException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrumpido");
        }
    }

    /**
     * Cola de bytes recibidos por notificación. Thread-safe; read() espera con
     * timeout. Sin dependencias de Android para poder probarla en el PC.
     */
    static final class RxBuffer {
        private final ArrayDeque<Byte> q = new ArrayDeque<Byte>();
        private IOException error;

        synchronized void append(byte[] data) {
            for (byte x : data) {
                q.addLast(x);
            }
            notifyAll();
        }

        synchronized int available() {
            return q.size();
        }

        synchronized void fail(String msg) {
            if (error == null) {
                error = new IOException(msg);
            }
            notifyAll();
        }

        synchronized int read(long timeoutMs) throws IOException {
            waitData(timeoutMs);
            return q.removeFirst() & 0xFF;
        }

        synchronized int readInto(byte[] b, int off, int len, long timeoutMs) throws IOException {
            waitData(timeoutMs);
            int n = 0;
            while (n < len && !q.isEmpty()) {
                b[off + n] = q.removeFirst();
                n++;
            }
            return n;
        }

        private void waitData(long timeoutMs) throws IOException {
            long end = System.currentTimeMillis() + timeoutMs;
            while (q.isEmpty()) {
                if (error != null) {
                    throw error;
                }
                long left = end - System.currentTimeMillis();
                if (left <= 0) {
                    throw new IOException("Sin respuesta del adaptador BLE");
                }
                try {
                    wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Interrumpido");
                }
            }
        }
    }
}
