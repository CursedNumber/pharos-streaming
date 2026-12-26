// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

import android.hardware.usb.UsbDevice;
import android.os.Bundle;
import android.os.IBinder;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Stores Android's "always open this app for this USB device" choice, which some
 * TVs (Sony X90J) leave out of their USB dialog. Runs as the adb shell user via
 * app_process, because setting it needs MANAGE_USB. See ../usb-always-open.sh.
 */
public final class UsbAlwaysOpen {
    private static final int USER = 0;

    public static void main(String[] args) throws Exception {
        try {
            run(args);
        } catch (InvocationTargetException e) {
            System.err.println("refused by Android: " + e.getCause());
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        String action = args[0], pkg = args[1];
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "usb");
        Object usb = Class.forName("android.hardware.usb.IUsbManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
        Class<?> api = Class.forName("android.hardware.usb.IUsbManager");
        Method hasDefaults = api.getMethod("hasDefaults", String.class, int.class);

        if (action.equals("clear")) {
            api.getMethod("clearDefaults", String.class, int.class).invoke(usb, pkg, USER);
        } else {
            int vid = Integer.parseInt(args[2], 16), pid = Integer.parseInt(args[3], 16);
            UsbDevice device = find(api, usb, vid, pid);
            if (device == null) {
                System.err.println("device " + args[2] + ":" + args[3] + " is not plugged in");
                System.exit(2);
            }
            System.out.println("device: " + device.getProductName());
            if (action.equals("set")) {
                api.getMethod("setDevicePackage", UsbDevice.class, String.class, int.class)
                        .invoke(usb, device, pkg, USER);
            }
        }
        System.out.println(pkg + " has an always-open choice: " + hasDefaults.invoke(usb, pkg, USER));
    }

    private static UsbDevice find(Class<?> api, Object usb, int vid, int pid) throws Exception {
        Bundle devices = new Bundle();
        api.getMethod("getDeviceList", Bundle.class).invoke(usb, devices);
        devices.setClassLoader(UsbDevice.class.getClassLoader());
        for (String name : devices.keySet()) {
            UsbDevice d = devices.getParcelable(name);
            if (d.getVendorId() == vid && d.getProductId() == pid) return d;
        }
        return null;
    }
}
