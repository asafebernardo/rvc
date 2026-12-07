package com.rvc.agent;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.widget.SwitchCompat;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class AppAdapter extends RecyclerView.Adapter<AppAdapter.Holder> {
    interface ChangeListener {
        void onAllowedChanged();
    }

    private static final ExecutorService ICONS = Executors.newFixedThreadPool(2);

    private final List<AppCatalog.Entry> all = new ArrayList<>();
    private final List<AppCatalog.Entry> shown = new ArrayList<>();
    private final ChangeListener listener;
    private String query = "";

    AppAdapter(ChangeListener listener) {
        this.listener = listener;
    }

    void setApps(List<AppCatalog.Entry> apps) {
        all.clear();
        all.addAll(apps);
        apply();
    }

    void filter(String text) {
        query = text == null ? "" : text.trim().toLowerCase(Locale.getDefault());
        apply();
    }

    private void apply() {
        shown.clear();
        for (AppCatalog.Entry entry : all) {
            if (query.isEmpty()
                    || entry.label.toLowerCase(Locale.getDefault()).contains(query)
                    || entry.packageName.toLowerCase(Locale.ROOT).contains(query)) {
                shown.add(entry);
            }
        }
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_app, parent, false);
        return new Holder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        AppCatalog.Entry app = shown.get(position);
        holder.label.setText(app.label);
        holder.pkg.setText(app.packageName);
        holder.toggle.setOnCheckedChangeListener(null);
        holder.toggle.setChecked(AllowedApps.isAllowed(holder.itemView.getContext(), app.packageName));
        holder.toggle.setOnCheckedChangeListener((button, checked) -> {
            AllowedApps.setAllowed(button.getContext(), app.packageName, checked);
            listener.onAllowedChanged();
        });
        holder.icon.setTag(app.packageName);
        holder.icon.setImageDrawable(null);
        Context appContext = holder.itemView.getContext().getApplicationContext();
        ICONS.execute(() -> {
            Drawable icon;
            try {
                icon = appContext.getPackageManager().getApplicationIcon(app.packageName);
            } catch (PackageManager.NameNotFoundException error) {
                return;
            }
            holder.icon.post(() -> {
                if (app.packageName.equals(holder.icon.getTag())) holder.icon.setImageDrawable(icon);
            });
        });
    }

    @Override
    public int getItemCount() {
        return shown.size();
    }

    static final class Holder extends RecyclerView.ViewHolder {
        final ImageView icon;
        final TextView label;
        final TextView pkg;
        final SwitchCompat toggle;

        Holder(View view) {
            super(view);
            icon = view.findViewById(R.id.icon);
            label = view.findViewById(R.id.label);
            pkg = view.findViewById(R.id.pkg);
            toggle = view.findViewById(R.id.toggle);
        }
    }
}
