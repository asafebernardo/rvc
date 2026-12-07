package com.rvc.agent;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.Collator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

final class AppCatalog {
    private AppCatalog() {}

    static final class Entry {
        final String packageName;
        final String label;

        Entry(String packageName, String label) {
            this.packageName = packageName;
            this.label = label;
        }
    }

    static List<Entry> load(Context context) {
        PackageManager manager = context.getPackageManager();
        Intent probe = new Intent(Intent.ACTION_MAIN);
        probe.addCategory(Intent.CATEGORY_LAUNCHER);
        LinkedHashMap<String, Entry> found = new LinkedHashMap<>();
        for (ResolveInfo info : manager.queryIntentActivities(probe, 0)) {
            if (info.activityInfo == null) continue;
            String packageName = info.activityInfo.packageName;
            if (packageName == null || packageName.equals(context.getPackageName())) continue;
            if (found.containsKey(packageName)) continue;
            CharSequence raw = info.loadLabel(manager);
            String label = clean(raw == null ? packageName : raw.toString());
            if (label.isEmpty()) label = packageName;
            found.put(packageName, new Entry(packageName, label));
        }
        List<Entry> entries = new ArrayList<>(found.values());
        Collator collator = Collator.getInstance();
        entries.sort((left, right) -> collator.compare(left.label, right.label));
        return entries;
    }

    static JSONArray allowedJson(Context context) {
        JSONArray array = new JSONArray();
        for (Entry entry : load(context)) {
            if (!AllowedApps.isAllowed(context, entry.packageName)) continue;
            JSONObject item = new JSONObject();
            try {
                item.put("package", entry.packageName);
                item.put("label", entry.label);
            } catch (JSONException ignored) {
                continue;
            }
            array.put(item);
        }
        return array;
    }

    private static String clean(String value) {
        String cleaned = value.replaceAll("[\\p{Cntrl}]", " ").trim().replaceAll(" +", " ");
        if (cleaned.length() > 80) return cleaned.substring(0, 80);
        return cleaned;
    }
}
