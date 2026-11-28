package com.example.offlinevideoplayer;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.content.ContentUris;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Size;


import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.io.ByteArrayOutputStream;

@CapacitorPlugin(
    name = "MediaLibrary",
    permissions = {
        @Permission(alias = "videos", strings = { Manifest.permission.READ_MEDIA_VIDEO }),
        @Permission(alias = "storage", strings = { Manifest.permission.READ_EXTERNAL_STORAGE })
    }
)
public class MediaLibraryPlugin extends Plugin {

    private String alias() {
        return Build.VERSION.SDK_INT >= 33 ? "videos" : "storage";
    }

    @PluginMethod
    public void scan(PluginCall call) {
        if (getPermissionState(alias()) != PermissionState.GRANTED) {
            requestPermissionForAlias(alias(), call, "permCallback");
        } else {
            doScan(call);
        }
    }

    @PermissionCallback
    private void permCallback(PluginCall call) {
        if (getPermissionState(alias()) == PermissionState.GRANTED) doScan(call);
        else call.reject("permission denied");
    }

    private void doScan(PluginCall call) {
        JSArray arr = new JSArray();
        String[] proj = {
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DATA,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT
        };
        try (Cursor c = getContext().getContentResolver().query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, proj, null, null,
                MediaStore.Video.Media.DATE_ADDED + " DESC")) {
            if (c != null) {
                while (c.moveToNext()) {
                    String path = c.getString(5);
                    if (path == null) continue;
                    JSObject o = new JSObject();
                    o.put("id", c.getLong(0));
                    o.put("name", c.getString(1));
                    o.put("size", c.getLong(2));
                    o.put("duration", c.getLong(3));
                    o.put("added", c.getLong(4));
                    o.put("path", path);
                    o.put("folder", c.getString(6));
                    o.put("w", c.getInt(7));
                    o.put("h", c.getInt(8));
                    arr.put(o);
                }
            }
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
            return;
        }
        JSObject res = new JSObject();
        res.put("videos", arr);
        call.resolve(res);
    }

    @PluginMethod
    public void play(PluginCall call) {
        try {
            JSArray ids = call.getArray("ids");
            JSArray names = call.getArray("names");
            JSArray sizes = call.getArray("sizes");
            JSArray positions = call.getArray("positions");
            int n = ids.length();
            String[] idList = new String[n];
            String[] nameList = new String[n];
            long[] sizeList = new long[n];
            long[] positionList = new long[n];
            for (int i = 0; i < n; i++) {
                idList[i] = ids.getString(i);
                nameList[i] = names.getString(i);
                sizeList[i] = sizes.getLong(i);
                positionList[i] = (long) (positions.getDouble(i) * 1000);
            }
            Intent intent = new Intent(getContext(), PlayerActivity.class);
            intent.putExtra("ids", idList);
            intent.putExtra("names", nameList);
            intent.putExtra("sizes", sizeList);
            intent.putExtra("positions", positionList);
            intent.putExtra("index", call.getInt("index", 0));
            getActivity().startActivity(intent);
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void getState(PluginCall call) {
        SharedPreferences prefs = getContext().getSharedPreferences(PlayerActivity.PREFS, Context.MODE_PRIVATE);
        JSArray states = new JSArray();
        for (String key : prefs.getAll().keySet()) {
            if (!key.startsWith("t_")) continue;
            String id = key.substring(2);
            JSObject o = new JSObject();
            o.put("id", id);
            o.put("played", prefs.getLong(key, 0));
            o.put("position", prefs.getLong("p_" + id, 0) / 1000.0);
            states.put(o);
        }
        JSObject res = new JSObject();
        res.put("states", states);
        call.resolve(res);
    }

    @PluginMethod
    public void thumbnail(PluginCall call) {
        try {
            String idStr = call.getString("id");
            String path = call.getString("path");
            Bitmap bmp;
            if (Build.VERSION.SDK_INT >= 29) {
                Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, Long.parseLong(idStr));
                bmp = getContext().getContentResolver().loadThumbnail(uri, new Size(360, 220), null);
            } else {
                bmp = android.media.ThumbnailUtils.createVideoThumbnail(path, MediaStore.Video.Thumbnails.MINI_KIND);
            }
            if (bmp == null) { call.reject("no thumbnail"); return; }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 75, bos);
            JSObject r = new JSObject();
            r.put("data", "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP));
            call.resolve(r);
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }
}
