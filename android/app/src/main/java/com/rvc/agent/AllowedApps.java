package com.rvc.agent;

import android.content.Context;
import android.content.SharedPreferences;

final class AllowedApps {
    private static final String PREF = "allowed";

    private AllowedApps() {}

    static boolean isAllowed(Context context, String packageName) {
        return prefs(context).getBoolean(packageName, false);
    }

    static void setAllowed(Context context, String packageName, boolean allowed) {
        prefs(context).edit().putBoolean(packageName, allowed).commit();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }
}
