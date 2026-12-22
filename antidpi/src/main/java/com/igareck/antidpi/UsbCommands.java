/* Copyright (C) 2026 Igor Krauch. SPDX-License-Identifier: GPL-3.0-or-later */
package com.igareck.antidpi;

/** Commands for a terminal opened in the extracted SDK Platform-Tools directory. */
enum UsbCommands {
    WINDOWS(".\\adb.exe", '"'),
    UNIX("./adb", '\'');

    private final String adb;
    private final char quote;

    UsbCommands(String adb,char quote){
        this.adb=adb;
        this.quote=quote;
    }

    String devices(){return adb+" devices -l";}

    String start(){
        return adb+" -d shell "+quote+"content read --uri content://"+
            AppIdentity.PACKAGE_NAME+".usb/start | sh"+quote;
    }

    String start(boolean usbMode){
        String command=start();
        if(!usbMode)return command;
        // Changing the USB configuration may briefly remove the wired ADB transport.
        if(this==WINDOWS)return "for ($usbTry = 0; $usbTry -lt 8; $usbTry++) { "
            +command+"; if ($LASTEXITCODE -eq 0) { break }; Start-Sleep -Seconds 2 }";
        return "for usb_try in 1 2 3 4 5 6 7 8; do "+command+" && break; sleep 2; done";
    }
}
