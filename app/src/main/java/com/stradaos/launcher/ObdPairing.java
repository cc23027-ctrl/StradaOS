package com.stradaos.launcher;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

/**
 * Responde a la solicitud de emparejamiento del sistema para el adaptador OBD elegido.
 *
 * Antes la app llamaba a createBond() y no respondía a PAIRING_REQUEST: si el
 * adaptador pedía PIN, el diálogo del sistema no se contestaba y el emparejamiento
 * fallaba (en el coche aparecía como "código incorrecto"). Aquí se envía el PIN
 * directamente y, si el adaptador lo rechaza, se prueba el siguiente de la lista.
 */
final class ObdPairing {

    static final String ACTION_PAIRING_REQUEST = "android.bluetooth.device.action.PAIRING_REQUEST";
    static final String EXTRA_VARIANT = "android.bluetooth.device.extra.PAIRING_VARIANT";
    static final int VARIANT_PIN = 0;
    static final int VARIANT_PASSKEY_CONFIRMATION = 2;

    /** PIN habituales de adaptadores ELM327. Se prueban en este orden. */
    static final String[] PINS = {"1234", "0000", "6789"};

    private static String target;
    private static int pinIndex;
    private static Context appCtx;
    private static BroadcastReceiver receiver;

    private ObdPairing() {
    }

    /** Llamar antes de createBond(). Registra el receptor de PIN para esa dirección. */
    static synchronized void begin(Context ctx, String address) {
        appCtx = ctx.getApplicationContext();
        target = address;
        pinIndex = 0;
        if (receiver == null) {
            receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    int variant = intent.getIntExtra(EXTRA_VARIANT, VARIANT_PIN);
                    String action = handle(d, variant);
                    if (!"ignorado".equals(action)) {
                        try {
                            abortBroadcast(); // evita que aparezca el diálogo del sistema
                        } catch (Throwable ignored) {
                        }
                    }
                }
            };
            IntentFilter f = new IntentFilter(ACTION_PAIRING_REQUEST);
            f.setPriority(1000);
            try {
                appCtx.registerReceiver(receiver, f);
            } catch (Throwable t) {
                receiver = null;
                Obd.log("no pude escuchar el emparejamiento: " + t);
            }
        }
    }

    /** Llamar al terminar (emparejado o sin más intentos). */
    static synchronized void end() {
        target = null;
        if (receiver != null && appCtx != null) {
            try {
                appCtx.unregisterReceiver(receiver);
            } catch (Throwable ignored) {
            }
        }
        receiver = null;
    }

    /**
     * Responde a una solicitud concreta. Devuelve la acción tomada:
     * "pin:XXXX", "confirmacion" o "ignorado" (otro dispositivo).
     */
    static synchronized String handle(BluetoothDevice d, int variant) {
        if (d == null || target == null || !target.equalsIgnoreCase(d.getAddress())) {
            return "ignorado";
        }
        try {
            if (variant == VARIANT_PASSKEY_CONFIRMATION) {
                d.setPairingConfirmation(true);
                Obd.log("emparejamiento: confirmado");
                return "confirmacion";
            }
            String pin = PINS[Math.min(pinIndex, PINS.length - 1)];
            d.setPin(pin.getBytes("US-ASCII"));
            Obd.log("emparejamiento: enviando PIN " + pin);
            return "pin:" + pin;
        } catch (Throwable t) {
            Obd.log("emparejamiento: no pude responder al PIN: " + t);
            return "ignorado";
        }
    }

    /** Tras un fallo de emparejamiento: pasa al siguiente PIN. Devuelve false si ya no quedan. */
    static synchronized boolean nextPin() {
        if (pinIndex + 1 < PINS.length) {
            pinIndex++;
            return true;
        }
        return false;
    }

    static synchronized String currentPin() {
        return PINS[Math.min(pinIndex, PINS.length - 1)];
    }

    /** Lanza el emparejamiento (createBond) y devuelve si el sistema lo aceptó. */
    static boolean createBond(BluetoothDevice d) {
        try {
            return (Boolean) d.getClass().getMethod("createBond", (Class<?>[]) null).invoke(d, (Object[]) null);
        } catch (Throwable t) {
            return false;
        }
    }
}
