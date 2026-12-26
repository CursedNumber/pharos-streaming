// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

package io.github.cursednumber.trireme;

import android.hardware.usb.UsbDevice;
import android.os.Bundle;
import android.os.IBinder;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;

/**
 * Stores Android's "always open this app for this USB device" choice, which the
 * Android TV version of the USB dialog has no checkbox for.
 *
 * The app itself never runs this: setting the choice needs MANAGE_USB, which only
 * the adb shell user holds. The Pharos panel and rig/usb-always-open.sh start it
 * over adb, straight from the installed APK, with app_process:
 *
 *   UsbAlwaysOpen status|set|clear <package> [vid:pid ...]
 *
 * It only touches the listed devices that are plugged in now. Output is one
 * tab-separated record per line: "device vid:pid name", then "choice true|false".
 */
public final class UsbAlwaysOpen {
    private static final int USER = 0;

    public static void main(String[] args) throws Exception {
        try {
            run(args[0], args[1], Arrays.asList(args).subList(2, args.length));
        } catch (InvocationTargetException e) {
            System.err.println("refused by Android: " + e.getCause());
            System.exit(1);
        }
    }

    private static void run(String action, String pkg, java.util.List<String> ids) throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "usb");
        Object usb = Class.forName("android.hardware.usb.IUsbManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
        Class<?> api = Class.forName("android.hardware.usb.IUsbManager");

        if (action.equals("clear")) {
            api.getMethod("clearDefaults", String.class, int.class).invoke(usb, pkg, USER);
        }
        Bundle devices = new Bundle();
        api.getMethod("getDeviceList", Bundle.class).invoke(usb, devices);
        devices.setClassLoader(UsbDevice.class.getClassLoader());
        Method setPackage = api.getMethod(
                "setDevicePackage", UsbDevice.class, String.class, int.class);
        for (String key : devices.keySet()) {
            UsbDevice d = devices.getParcelable(key);
            String id = String.format("%04x:%04x", d.getVendorId(), d.getProductId());
            if (!ids.contains(id)) continue;
            if (action.equals("set")) setPackage.invoke(usb, d, pkg, USER);
            String name = String.valueOf(d.getProductName()).replaceAll("\\p{Cntrl}", " ");
            System.out.println("device\t" + id + "\t" + name);
        }
        Object chosen = api.getMethod("hasDefaults", String.class, int.class)
                .invoke(usb, pkg, USER);
        System.out.println("choice\t" + chosen);
    }
}
