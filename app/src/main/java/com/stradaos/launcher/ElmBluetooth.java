package com.stradaos.launcher;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.os.Build;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;

/**
 * Abre el enlace con un adaptador Bluetooth elegido en la app.
 *
 * Decide el transporte según el tipo que anuncia el propio dispositivo:
 *   - CLASSIC (solo clásico)  -> SPP (RFCOMM). Igual que antes.
 *   - LE (solo baja energía)  -> GATT/BLE.
 *   - DUAL / desconocido      -> si está emparejado, SPP y luego BLE; si no, BLE y luego SPP.
 *
 * El SPP conserva los 3 intentos originales (inseguro, seguro y canal 1 por reflexión)
 * con el mismo watchdog de 20 s.
 */
final class ElmBluetooth {

    /** UUID estándar del perfil Serial Port (SPP). No es inventado: viene del Bluetooth SIG. */
    static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    static final long SPP_WATCHDOG_MS = Obd.BT_LIMIT_MS;
    static final int ATTEMPTS = 3;

    private ElmBluetooth() {
    }

    /** Par de flujos ya conectados más el objeto que hay que cerrar al terminar. */
    static final class Link implements Closeable {
        final InputStream in;
        final OutputStream out;
        private final Closeable handle;

        Link(InputStream in, OutputStream out, Closeable handle) {
            this.in = in;
            this.out = out;
            this.handle = handle;
        }

        @Override
        public void close() {
            try {
                if (handle != null) {
                    handle.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    static Link open(Context ctx, String address) throws IOException {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            throw new IOException("Este equipo no tiene Bluetooth");
        }
        if (!adapter.isEnabled()) {
            throw new IOException("El Bluetooth está apagado");
        }
        BluetoothDevice device = adapter.getRemoteDevice(address);
        try {
            adapter.cancelDiscovery(); // el descubrimiento compite con la conexión
        } catch (Throwable ignored) {
        }

        int type = deviceType(device);
        boolean bonded = isBonded(device);
        Obd.log("Bluetooth: tipo " + typeName(type) + (bonded ? ", emparejado" : ", sin emparejar"));

        // Orden de intentos:
        //  - solo BLE                     -> BLE
        //  - solo clásico                 -> SPP
        //  - clásico y BLE sin emparejar  -> BLE primero (los ELM azules pequeños van así, sin PIN)
        //  - clásico y BLE emparejado     -> SPP primero
        boolean bleFirst = type == BluetoothDevice.DEVICE_TYPE_LE
                || (type != BluetoothDevice.DEVICE_TYPE_CLASSIC && !bonded);
        boolean canBle = type != BluetoothDevice.DEVICE_TYPE_CLASSIC && Build.VERSION.SDK_INT >= 18;
        boolean canSpp = type != BluetoothDevice.DEVICE_TYPE_LE;

        IOException last = null;
        if (bleFirst && canBle) {
            try {
                return openBle(requireContext(ctx), device);
            } catch (IOException e) {
                last = e;
                Obd.log("BLE no conectó: " + e.getMessage());
            }
        }
        if (canSpp) {
            try {
                return openSpp(device);
            } catch (IOException e) {
                last = e;
                Obd.log("SPP no conectó: " + e.getMessage());
            }
        }
        if (!bleFirst && canBle) {
            try {
                return openBle(requireContext(ctx), device);
            } catch (IOException e) {
                last = e;
                Obd.log("BLE no conectó: " + e.getMessage());
            }
        }
        throw last != null ? last : new IOException("No se pudo conectar");
    }

    private static Context requireContext(Context ctx) throws IOException {
        if (ctx == null) {
            throw new IOException("Sin contexto de la aplicación para BLE");
        }
        return ctx;
    }

    private static boolean isBonded(BluetoothDevice device) {
        try {
            return device.getBondState() == BluetoothDevice.BOND_BONDED;
        } catch (Throwable t) {
            return false;
        }
    }

    private static int deviceType(BluetoothDevice device) {
        if (Build.VERSION.SDK_INT >= 18) {
            try {
                return device.getType();
            } catch (Throwable ignored) {
            }
        }
        return BluetoothDevice.DEVICE_TYPE_UNKNOWN;
    }

    private static String typeName(int type) {
        switch (type) {
            case BluetoothDevice.DEVICE_TYPE_CLASSIC: return "clásico";
            case BluetoothDevice.DEVICE_TYPE_LE: return "solo BLE";
            case BluetoothDevice.DEVICE_TYPE_DUAL: return "clásico y BLE";
            default: return "desconocido";
        }
    }

    private static Link openSpp(BluetoothDevice device) throws IOException {
        IOException failure = null;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            Obd.beat();
            BluetoothSocket socket = null;
            Runnable watchdog = null;
            try {
                socket = createSocket(device, attempt);
                final BluetoothSocket s = socket;
                watchdog = new Runnable() {
                    @Override
                    public void run() {
                        Obd.log("el Bluetooth no contestó en 20 s: se corta el intento");
                        Obd.aside(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    s.close();
                                } catch (Throwable ignored) {
                                }
                            }
                        });
                    }
                };
                Obd.aux().postDelayed(watchdog, SPP_WATCHDOG_MS);
                socket.connect();
                Obd.aux().removeCallbacks(watchdog);
                return new Link(socket.getInputStream(), socket.getOutputStream(), socket);
            } catch (Throwable t) {
                if (watchdog != null) {
                    Obd.aux().removeCallbacks(watchdog);
                }
                if (socket != null) {
                    try {
                        socket.close();
                    } catch (Throwable ignored) {
                    }
                }
                failure = t instanceof IOException ? (IOException) t : new IOException(String.valueOf(t));
            }
        }
        throw failure != null ? failure : new IOException("No se pudo conectar");
    }

    private static BluetoothSocket createSocket(BluetoothDevice device, int attempt) throws IOException {
        try {
            if (attempt == 0) {
                return device.createInsecureRfcommSocketToServiceRecord(SPP);
            }
            if (attempt == 1) {
                return device.createRfcommSocketToServiceRecord(SPP);
            }
            // Canal 1 directo: algunos clones no anuncian el registro SPP y solo responden así.
            return (BluetoothSocket) device.getClass()
                    .getMethod("createRfcommSocket", Integer.TYPE)
                    .invoke(device, 1);
        } catch (Throwable t) {
            throw new IOException("No se pudo crear el canal SPP: " + t);
        }
    }

    private static Link openBle(Context ctx, BluetoothDevice device) throws IOException {
        IOException failure = null;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            Obd.beat();
            BleElmTransport ble = new BleElmTransport(ctx);
            try {
                ble.connect(device);
                return new Link(ble.input(), ble.output(), ble);
            } catch (IOException e) {
                failure = e;
                ble.close();
                Obd.log("BLE intento " + (attempt + 1) + " de " + ATTEMPTS + ": " + e.getMessage());
                sleepQuiet(1500); // Android suele fallar el primer intento con GATT 133
            }
        }
        throw failure != null ? failure : new IOException("No se pudo conectar por BLE");
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
