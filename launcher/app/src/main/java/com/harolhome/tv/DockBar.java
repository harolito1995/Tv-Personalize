package com.harolhome.tv;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The single row of favourite app tiles on the home screen.
 * Favourites come from {@link Prefs} and are edited with a long-press on a tile. Tiles are
 * plain views in a horizontal LinearLayout, so the D-pad moves between them with normal focus
 * search; {@link MainActivity} wires up/down/ends.
 */
final class DockBar {

    static final int APP_SLOTS = 8;
    static final float FOCUS_SCALE = 1.06f;

    private static final int KIND_APP = 1;

    interface Callbacks {
        /** A tile got focus; index is its position in the row. */
        void onTileFocused(int index, int color);

        /** The row was rebuilt: tile views and ids changed, so re-apply any focus wiring. */
        void onRebuilt();

        /** User chose to add an app from a tile menu while the dock has free slots. */
        void onAddFavouriteRequested();

        /** Dock became empty after removing the last pinned app. */
        void onDockEmpty();
    }

    private static final class Item {
        final int kind;
        final String label;
        final ComponentName component;
        final String pkg;
        final String key;
        Drawable banner;
        Drawable icon;
        View tile;
        ImageView art;
        ImageView glyph;
        boolean loading;
        int ambientColor;

        Item(int kind, String label, ComponentName component) {
            this.kind = kind;
            this.label = label;
            this.component = component;
            this.pkg = component != null ? component.getPackageName() : "";
            this.key = component != null ? component.flattenToShortString() : "";
        }
    }

    private static final ExecutorService EXEC = Executors.newFixedThreadPool(2);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final Activity act;
    private final LinearLayout row;
    private final Callbacks callbacks;
    private final float density;
    private final List<Item> items = new ArrayList<>();
    private LauncherTheme theme;

    DockBar(Activity act, LinearLayout row, Callbacks callbacks) {
        this.act = act;
        this.row = row;
        this.callbacks = callbacks;
        this.density = act.getResources().getDisplayMetrics().density;
        this.theme = LauncherTheme.byId(Prefs.theme(act));
    }

    void setTheme(LauncherTheme t) {
        theme = t;
    }

    int size() {
        return items.size();
    }

    View tile(int index) {
        return index >= 0 && index < items.size() ? items.get(index).tile : null;
    }

    /** Index of the app with this key (component), or -1. */
    int indexOfKey(String key) {
        if (key == null) return -1;
        for (int i = 0; i < items.size(); i++) {
            if (key.equals(items.get(i).key)) return i;
        }
        return -1;
    }

    /** Focuses a tile (clamped to the row). False when the row is empty. */
    boolean focus(int index) {
        View t = tile(Math.max(0, Math.min(index, items.size() - 1)));
        return t != null && t.requestFocus();
    }

    /** Rebuilds the row from the current favourites and installed apps. */
    void reload() {
        items.clear();
        row.removeAllViews();

        PackageManager pm = act.getPackageManager();
        Set<String> installed = AppAdapter.installedLaunchablePackages(act);
        int apps = 0;
        for (String pkg : Prefs.syncFavourites(act, installed, APP_SLOTS)) {
            if (apps >= APP_SLOTS) break;
            Intent launch = AppAdapter.launchIntentForPackage(pm, pkg);
            if (launch == null || launch.getComponent() == null) continue;
            ComponentName cn = launch.getComponent();
            if (indexOfKey(cn.flattenToShortString()) >= 0) continue;
            items.add(new Item(KIND_APP, labelOf(pm, cn, pkg), cn));
            apps++;
        }

        LayoutInflater inflater = LayoutInflater.from(act);
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            View cell = inflater.inflate(R.layout.item_dock, row, false);
            bindCell(cell, it, i);
            row.addView(cell);
            if (it.kind == KIND_APP) loadArt(it);
        }
        callbacks.onRebuilt();
    }

    private static String labelOf(PackageManager pm, ComponentName cn, String pkg) {
        try {
            return String.valueOf(pm.getActivityInfo(cn, 0).loadLabel(pm));
        } catch (Exception e) {
            return pkg;
        }
    }

    // ---- tiles -----------------------------------------------------------------------------------

    private void bindCell(View cell, Item it, int index) {
        FrameLayout tile = cell.findViewById(R.id.tile);
        ImageView art = cell.findViewById(R.id.art);
        ImageView glyph = cell.findViewById(R.id.glyph);
        TextView inner = cell.findViewById(R.id.inner);
        TextView label = cell.findViewById(R.id.label);
        it.tile = tile;
        it.art = art;
        it.glyph = glyph;
        tile.setId(View.generateViewId());   // unique per tile so focus wiring can point at it

        final int radiusPx = act.getResources().getDimensionPixelSize(R.dimen.dock_tile_radius);
        ThemeKit.applyCard(tile, theme, radiusPx);
        tile.setContentDescription(it.label);

        label.setText(it.label);
        label.setTextColor(theme.textSecondary);
        label.setVisibility(View.VISIBLE);
        inner.setVisibility(View.GONE);
        Drawable[] cached = AppAdapter.cacheGet(it.key);
        if (cached != null) {
            it.banner = cached[0];
            it.icon = cached[1];
        }
        bindArt(it);
        tile.setOnClickListener(v -> launch(it));
        tile.setOnLongClickListener(v -> {
            showMenu(v, it);
            return true;
        });

        tile.setOnFocusChangeListener((v, focused) -> {
            float s = focused ? FOCUS_SCALE : 1f;
            v.animate().scaleX(s).scaleY(s)
                    .setDuration(focused ? 130 : 100)
                    .setInterpolator(new DecelerateInterpolator(1.6f))
                    .start();
            v.setElevation(focused ? 10f * density : 0f);
            if (label != null) {
                label.setTextColor(focused ? theme.textPrimary : theme.textSecondary);
            }
            if (focused) {
                // Elevation controls Z-ordering. DO NOT call bringToFront() because
                // in LinearLayout it removes and appends the child, reordering items!
                int c = it.ambientColor;
                if (c == 0) {
                    Drawable d = it.banner != null ? it.banner : it.icon;
                    if (d != null) {
                        c = it.ambientColor = AppColorExtractor.getOrExtract(it.key, d, theme.accent);
                    }
                }
                callbacks.onTileFocused(items.indexOf(it), c != 0 ? c : theme.accent);
            }
        });
    }

    private void bindArt(Item it) {
        if (it.art == null) return;
        if (it.ambientColor == 0) {
            Drawable d = it.banner != null ? it.banner : it.icon;
            if (d != null) {
                it.ambientColor = AppColorExtractor.getOrExtract(it.key, d, theme.accent);
            }
        }
        if (it.tile != null && it.tile.isFocused()) {
            callbacks.onTileFocused(items.indexOf(it), it.ambientColor != 0 ? it.ambientColor : theme.accent);
        }
        if (it.banner != null) {
            // Leanback banners carry the complete 16:9 artwork, matching All apps.
            it.art.setImageDrawable(it.banner);
            it.art.setVisibility(View.VISIBLE);
            it.glyph.setVisibility(View.GONE);
            return;
        }
        if (it.icon != null) {
            // Square icon only as a fallback for apps that publish no banner.
            it.art.setVisibility(View.GONE);
            it.glyph.setImageTintList(null);
            it.glyph.setImageDrawable(it.icon);
            FrameLayout.LayoutParams glp = (FrameLayout.LayoutParams) it.glyph.getLayoutParams();
            glp.gravity = Gravity.CENTER;
            glp.width = glp.height = (int) (30 * density);
            it.glyph.setLayoutParams(glp);
            it.glyph.setVisibility(View.VISIBLE);
        }
    }

    private void loadArt(final Item it) {
        if ((it.banner != null || it.icon != null) || it.loading) return;
        it.loading = true;
        EXEC.execute(() -> {
            final Drawable[] art = AppAdapter.loadArtwork(act, it.component);
            MAIN.post(() -> {
                it.loading = false;
                if (art == null || !items.contains(it)) return;   // gone, or the row was rebuilt
                it.banner = art[0];
                it.icon = art[1];
                bindArt(it);
            });
        });
    }

    private void launch(Item it) {
        if (it.tile != null) {
            it.tile.animate().scaleX(0.97f).scaleY(0.97f).setDuration(60).start();
        }
        Intent i = AppAdapter.launchIntentForPackage(act.getPackageManager(), it.pkg);
        if (i == null) {
            i = new Intent(Intent.ACTION_MAIN).setComponent(it.component);
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        long t0 = SystemClock.elapsedRealtime();
        try {
            act.startActivity(i);
            long t1 = SystemClock.elapsedRealtime();
            MainActivity.markAppLaunchStart(it.key, t0, t1 - t0);
            final String pkg = it.pkg;
            MAIN.post(() -> TopShelfStore.recordAppLaunch(act.getApplicationContext(), pkg));
        } catch (Exception ex) {
            Toast.makeText(act, act.getString(R.string.cant_open, it.label), Toast.LENGTH_SHORT).show();
        }
    }

    // ---- long-press menu -------------------------------------------------------------------------

    private void showMenu(View anchor, Item it) {
        View panel = LayoutInflater.from(act).inflate(R.layout.popup_inputs, null);
        ThemeKit.applyPopupPanel(panel, theme);
        LinearLayout rows = panel.findViewById(R.id.rows);
        final PopupWindow popup = new PopupWindow(panel, (int) (230 * density),
                ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));   // needed for Back to dismiss
        popup.setOutsideTouchable(true);
        popup.setAnimationStyle(0);
        popup.setElevation(0f);

        final int index = items.indexOf(it);
        Set<String> installed = AppAdapter.installedLaunchablePackages(act);
        if (index > 0) {
            addRow(rows, popup, R.drawable.ic_move_left, act.getString(R.string.move_left), () -> {
                if (Prefs.moveFavourite(act, it.pkg, -1, installed, APP_SLOTS)) reloadAndFocus(it.key);
            });
        }
        if (index >= 0 && index < items.size() - 1) {
            addRow(rows, popup, R.drawable.ic_move_right, act.getString(R.string.move_right), () -> {
                if (Prefs.moveFavourite(act, it.pkg, 1, installed, APP_SLOTS)) reloadAndFocus(it.key);
            });
        }
        if (items.size() < APP_SLOTS) {
            addRow(rows, popup, R.drawable.ic_apps, act.getString(R.string.dock_add_app),
                    callbacks::onAddFavouriteRequested);
        }
        addRow(rows, popup, R.drawable.ic_star, act.getString(R.string.remove_favourite), () -> {
            Set<String> freshInstalled = AppAdapter.installedLaunchablePackages(act);
            Prefs.removeFavourite(act, it.pkg, freshInstalled, APP_SLOTS);
            reload();
            Toast.makeText(act, act.getString(R.string.favourite_removed, size(), APP_SLOTS),
                    Toast.LENGTH_SHORT).show();
            if (size() > 0) {
                focus(Math.min(Math.max(0, index), size() - 1));
            } else {
                callbacks.onDockEmpty();
            }
        });
        addRow(rows, popup, R.drawable.ic_settings, act.getString(R.string.app_info), () -> {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + it.pkg));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                act.startActivity(i);
            } catch (ActivityNotFoundException ignored) {
            }
        });

        // The dock sits at the bottom of the screen, so open the menu above the tile.
        panel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        int panelH = panel.getMeasuredHeight();
        int margin = (int) (8 * density);
        int[] loc = new int[2];
        anchor.getLocationOnScreen(loc);
        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        int x = Math.max(0, Math.min(loc[0], dm.widthPixels - popup.getWidth() - margin));
        int y = loc[1] - panelH - margin;
        if (y < margin) y = loc[1] + anchor.getHeight() + margin;
        popup.showAtLocation(anchor, Gravity.TOP | Gravity.START, x, y);
        View first = rows.getChildAt(0);
        if (first != null) first.requestFocus();
    }

    private void reloadAndFocus(String key) {
        reload();
        final int idx = indexOfKey(key);
        row.post(() -> focus(idx >= 0 ? idx : 0));
    }

    private void addRow(LinearLayout rows, PopupWindow popup, int iconRes, String title, Runnable action) {
        View r = LayoutInflater.from(act).inflate(R.layout.item_menu, rows, false);
        ThemeKit.applyPopupRow(r, theme);
        ((ImageView) r.findViewById(R.id.icon)).setImageResource(iconRes);
        ((TextView) r.findViewById(R.id.title)).setText(title);
        r.setOnClickListener(v -> {
            popup.dismiss();
            action.run();
        });
        rows.addView(r);
    }
}
