/* Copyright (C) 2026 Igor Krauch. SPDX-License-Identifier: GPL-3.0-or-later */
package com.igareck.antidpi;
import android.os.Build;
import java.io.*;
import java.util.*;

/** Packet engine commands and the TCP compatibility behavior shared with Root. */
public final class PacketCommand {
    public static List<String> build(Catalogue catalogue,String executable,File work,String endpoint,String id,String instance,int port,boolean verbose)throws IOException {
        return build(catalogue,executable,work,endpoint,id,instance,port,verbose,false,"Q1");
    }
    public static List<String> build(Catalogue catalogue,String executable,File work,String endpoint,String id,String instance,int port,boolean verbose,boolean udp,String quic)throws IOException {
        return build(catalogue,executable,work,endpoint,id,instance,port,verbose,udp,quic,"D0");
    }
    public static List<String> build(Catalogue catalogue,String executable,File work,String endpoint,String id,String instance,int port,boolean verbose,boolean udp,String quic,String discord)throws IOException {
        QuicProfiles.hash(quic);DiscordProfiles.hash(discord);
        Catalogue.Recipe recipe=catalogue.get(id);ArrayList<String> command=new ArrayList<>();command.add(executable);
        boolean compatibleTcp=usesAvdCompatibleTcp(recipe);
        Collections.addAll(command,"--igareck-socket="+endpoint,"--igareck-profile="+id,"--igareck-instance="+instance,
            "--igareck-port="+port,"--qnum=0","--debug="+(verbose?1:0),
            "--lua-init=@"+new File(work,"zapret-lib.lua"),"--lua-init=@"+new File(work,"zapret-antidpi.lua"));
        if(!compatibleTcp&&recipe.needsGuard)command.add("--lua-init=@"+new File(work,"igareck-actual-tls.lua"));
        if(!compatibleTcp&&recipe.init!=null)command.add("--lua-init="+recipe.init);
        // SOCKS owns the external connection; no WinDivert/interface arguments are used.
        command.add("--filter-tcp=1-65535");
        command.addAll(tcpArgs(recipe,compatibleTcp));
        if(udp){
            Collections.addAll(command,"--igareck-udp=1","--igareck-quic="+quic,"--igareck-discord="+discord);
            appendUdpFilters(command,quic,discord);
        }
        return Collections.unmodifiableList(command);
    }
    public static List<String> youtube(Catalogue catalogue,String executable,File work,String endpoint,String instance,int[] numbers)throws IOException {
        if(numbers.length<1||numbers.length>5)throw new IOException("Число параллелей: 1–5");
        ArrayList<String> command=new ArrayList<>();command.add(executable);
        Collections.addAll(command,"--igareck-socket="+endpoint,"--igareck-profile=YOUTUBE","--igareck-instance="+instance,
            "--igareck-port=0","--qnum=0","--debug=0","--lua-init=@"+new File(work,"zapret-lib.lua"),
            "--lua-init=@"+new File(work,"zapret-antidpi.lua"),"--lua-init=@"+new File(work,"igareck-actual-tls.lua"));
        StringBuilder ids=new StringBuilder();Set<Integer> seen=new HashSet<>();
        boolean[] compatibleTcp=new boolean[numbers.length];
        for(int i=0;i<numbers.length;i++){
            int n=numbers[i];
            if(!seen.add(n))throw new IOException("Повтор стратегии");
            Catalogue.Recipe recipe=catalogue.get("T"+n);
            compatibleTcp[i]=usesAvdCompatibleTcp(recipe);
            if(ids.length()>0)ids.append(',');ids.append(n);
            // Each profile's generated TLS pattern has its own Lua name.
            if(!compatibleTcp[i]&&recipe.init!=null)command.add("--lua-init="+recipe.init.replace("public_tls_pattern","public_tls_pattern_T"+n));
        }
        command.add("--igareck-probes="+ids);
        for(int i=0;i<numbers.length;i++){
            int n=numbers[i];Catalogue.Recipe recipe=catalogue.get("T"+n);
            if(i>0)command.add("--new");
            Collections.addAll(command,"--filter-tcp=1-65535","--filter-mark="+n);
            for(String arg:tcpArgs(recipe,compatibleTcp[i]))command.add(arg.replace("public_tls_pattern","public_tls_pattern_T"+n));
        }
        return Collections.unmodifiableList(command);
    }

    static boolean usesAvdCompatibleTcp(Catalogue.Recipe recipe) {
        if (recipe == null || !("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE))) {
            return false;
        }
        for (String arg : recipe.args) {
            if (arg.startsWith("--lua-desync=fake:") || arg.startsWith("--lua-desync=hostfakesplit:")
                    || arg.startsWith("--lua-desync=fakedsplit:") || arg.startsWith("--lua-desync=fakeddisorder:")) {
                return true;
            }
        }
        return false;
    }

    static List<String> tcpArgs(Catalogue.Recipe recipe, boolean compatibleTcp) {
        if (!compatibleTcp) return recipe.args;
        String positions = "1,midsld";
        for (String arg : recipe.args) {
            if (arg.startsWith("--lua-desync=multisplit:pos=")) {
                positions = arg.substring("--lua-desync=multisplit:pos=".length()).split(":", 2)[0];
                break;
            }
        }
        // The emulator's virtual network may deliver fake TCP payloads as real bytes.
        // Use segmentation of the actual ClientHello on this network path.
        return Arrays.asList("--payload=tls_client_hello", "--lua-desync=multisplit:pos=" + positions);
    }

    static void appendUdpFilters(List<String> command, String quic, String discord) throws IOException {
        appendUdpFilters(command, quic, discord, "1-65535");
    }
    static void appendUdpFilters(List<String> command, String quic, String discord, String ports) throws IOException {
        String portFilter = "--filter-udp=" + ports;
        if (!"OFF".equals(quic)) {
            Collections.addAll(command, "--new", portFilter, "--filter-l7=quic");
            command.addAll(QuicProfiles.args(quic));
        }
        if (!"D0".equals(discord)) {
            Collections.addAll(command, "--new", portFilter, "--filter-l7=stun,discord",
                    "--out-range=-d10", "--payload=stun,discord_ip_discovery");
            command.addAll(DiscordProfiles.args(discord));
        }
    }

    private PacketCommand(){}
}
