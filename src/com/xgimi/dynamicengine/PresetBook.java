package com.xgimi.dynamicengine;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Named picture presets, stored as one flat JSON object of name -> preset JSON. */
final class PresetBook {
    static final int MAX_PRESETS = 12;
    static final int MAX_NAME_LENGTH = 24;
    /** Holds settings that were not saved anywhere when another preset was applied. */
    static final String UNSAVED = "Unsaved tweaks";

    private final TreeMap<String, String> presets = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    static PresetBook parse(String json) {
        PresetBook book = new PresetBook();
        for (Map.Entry<String, Object> e : WebControlServer.parseFlatJsonObject(json).entrySet()) {
            String name = cleanName(e.getKey());
            if (name == null || !(e.getValue() instanceof String)) {
                throw new IllegalArgumentException("Invalid preset");
            }
            // Normalizes the values and rejects anything that could not be applied later
            book.presets.put(name, SettingsCodec.presetJson(
                    SettingsCodec.withPreset(new ConfigStore.Settings(), (String) e.getValue())));
        }
        if (book.presets.size() > MAX_PRESETS + 1) throw new IllegalArgumentException("Too many presets");
        return book;
    }

    /** First-run presets, all based on the user's current tuning. */
    static PresetBook starter(ConfigStore.Settings current) {
        PresetBook book = new PresetBook();
        book.presets.put("My Settings", SettingsCodec.presetJson(current));

        ConfigStore.Settings sports = current.copy();
        sports.sdrDimmingStrength = sports.hdrDimmingStrength = ConfigStore.STRENGTH_SUBTLE;
        sports.brightenSpeed = ConfigStore.TRANSITION_HIGH;
        sports.dimSpeed = ConfigStore.TRANSITION_MEDIUM;
        sports.fftbEnabled = false;
        book.presets.put("Sports", SettingsCodec.presetJson(sports));

        ConfigStore.Settings day = sports.copy();
        day.sdrDimmingFloor = Math.max(120, current.sdrDimmingFloor);
        day.hdrDimmingFloor = Math.max(120, current.hdrDimmingFloor);
        book.presets.put("Daytime", SettingsCodec.presetJson(day));
        return book;
    }

    static String cleanName(String raw) {
        if (raw == null) return null;
        String n = raw.trim();
        if (n.isEmpty() || n.length() > MAX_NAME_LENGTH) return null;
        for (int i = 0; i < n.length(); i++) {
            if (Character.isISOControl(n.charAt(i))) return null;
        }
        return n;
    }

    String toJson() { return SettingsCodec.toJson(presets); }
    List<String> names() { return new ArrayList<>(presets.keySet()); }
    boolean contains(String name) { return name != null && presets.containsKey(name); }
    boolean delete(String name) { return name != null && presets.remove(name) != null; }

    /** Returns an error message, or null on success. Saving under an existing name replaces it. */
    String save(String rawName, ConfigStore.Settings s) {
        String name = cleanName(rawName);
        if (name == null) return "Preset name must be 1 to " + MAX_NAME_LENGTH + " characters";
        int used = presets.size() - (presets.containsKey(UNSAVED) ? 1 : 0);
        if (!presets.containsKey(name) && !UNSAVED.equalsIgnoreCase(name) && used >= MAX_PRESETS) {
            return "Preset limit reached (" + MAX_PRESETS + ")";
        }
        presets.remove(name); // so a change in letter case is kept
        presets.put(name, SettingsCodec.presetJson(s));
        return null;
    }

    /** Name of a preset that matches the current picture settings exactly, or null. */
    String activeName(ConfigStore.Settings current) {
        String cur = SettingsCodec.presetJson(current);
        for (Map.Entry<String, String> e : presets.entrySet()) {
            if (cur.equals(SettingsCodec.presetJson(SettingsCodec.withPreset(current, e.getValue())))) return e.getKey();
        }
        return null;
    }

    /** Returns current with the preset applied. Unsaved changes are kept under UNSAVED first. */
    ConfigStore.Settings apply(String name, ConfigStore.Settings current) {
        String json = presets.get(name);
        if (json == null) throw new IllegalArgumentException("Preset not found");
        if (activeName(current) == null) presets.put(UNSAVED, SettingsCodec.presetJson(current));
        return SettingsCodec.withPreset(current, json);
    }

    /** The preset after the active one, wrapping around; null if there are no presets. */
    String nextName(ConfigStore.Settings current) {
        if (presets.isEmpty()) return null;
        String active = activeName(current);
        String next = (active != null) ? presets.higherKey(active) : null;
        return next != null ? next : presets.firstKey();
    }
}