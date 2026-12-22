package com.rawexporter.core;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Read-only view of the photos in a card's DCIM folder. */
public class Catalog {
    // Strict DCF names: nothing that could contain a path separator or "..".
    private static final Pattern DIR = Pattern.compile("[0-9]{3}[A-Za-z0-9_]{5}");
    private static final Pattern FILE = Pattern.compile("[A-Za-z0-9_]{8}\\.(?i:ARW|JPG)");

    private final File dcim;

    public Catalog(File dcim) {
        this.dcim = dcim;
    }

    /** Resolves "100MSDCF/DSC00001.ARW", or returns null if it isn't a photo on the card. */
    public File resolve(String path) {
        String[] parts = path.split("/", -1);
        if (parts.length != 2 || !DIR.matcher(parts[0]).matches() || !FILE.matcher(parts[1]).matches())
            return null;
        File file = new File(new File(dcim, parts[0]), parts[1]);
        return file.isFile() ? file : null;
    }

    /** Folder names, newest (highest number) first. */
    private List<String> folders() {
        List<String> dirs = new ArrayList<String>();
        String[] names = dcim.list();
        if (names != null) {
            for (String name : names) {
                if (DIR.matcher(name).matches() && new File(dcim, name).isDirectory())
                    dirs.add(name);
            }
        }
        Collections.sort(dirs, Collections.reverseOrder());
        return dirs;
    }

    /** Every shot on the card as "DIR/FILE", newest first: the RAW, or the JPG if there is no RAW. */
    public List<String> shots() {
        List<String> shots = new ArrayList<String>();
        for (String dir : folders()) {
            String[] names = new File(dcim, dir).list();
            if (names == null) continue;
            Arrays.sort(names, Collections.reverseOrder());
            Set<String> raws = new HashSet<String>();
            for (String name : names)
                if (isRaw(name)) raws.add(name.substring(0, 8));
            for (String name : names)
                if (FILE.matcher(name).matches() && (isRaw(name) || !raws.contains(name.substring(0, 8))))
                    shots.add(dir + "/" + name);
        }
        return shots;
    }

    private static boolean isRaw(String name) {
        return FILE.matcher(name).matches() && name.toUpperCase(Locale.US).endsWith(".ARW");
    }

    public String foldersJson() {
        List<String> dirs = folders();
        StringBuilder json = new StringBuilder("[");
        for (String dir : dirs) {
            if (json.length() > 1) json.append(',');
            json.append('"').append(dir).append('"');
        }
        return json.append(']').toString();
    }

    /** Photos in a folder, newest first, or null if there is no such folder. */
    public String filesJson(String dir) {
        if (dir == null || !DIR.matcher(dir).matches()) return null;
        String[] names = new File(dcim, dir).list();
        if (names == null) return null;
        Arrays.sort(names, Collections.reverseOrder());
        List<String> paths = new ArrayList<String>();
        for (String name : names) paths.add(dir + "/" + name);
        return describe(paths);
    }

    /** Details of the given photos, in order, leaving out any that aren't on the card. */
    public String describe(List<String> paths) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        StringBuilder json = new StringBuilder("[");
        for (String path : paths) {
            File file = resolve(path);
            if (file == null) continue;
            if (json.length() > 1) json.append(',');
            json.append("{\"path\":\"").append(path).append("\",\"name\":\"").append(file.getName())
                .append("\",\"size\":").append(file.length())
                .append(",\"time\":\"").append(format.format(new Date(file.lastModified())))
                .append("\"}");
        }
        return json.append(']').toString();
    }
}
