package com.kltyton.companioncall.client.preview;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.nbt.CompoundTag;

/** Client-thread cache of sanitized templates. Entity loaders can mutate their own copy. */
final class PreviewAppearance {
    private static final int MAX_LENGTH = 16 * 1024;
    private static final int MAX_ENTRIES = 32;
    private static final Map<String, CompoundTag> TEMPLATES = new LinkedHashMap<>(32, 0.75f, true);

    private PreviewAppearance() {}

    static CompoundTag load(String appearance) throws CommandSyntaxException {
        if (appearance.length() > MAX_LENGTH) return prepare(appearance);
        CompoundTag template = TEMPLATES.get(appearance);
        if (template == null) {
            template = prepare(appearance);
            if (TEMPLATES.size() >= MAX_ENTRIES) TEMPLATES.remove(TEMPLATES.keySet().iterator().next());
            TEMPLATES.put(appearance, template);
        }
        return template.copy();
    }

    static void clear() {
        TEMPLATES.clear();
    }

    private static CompoundTag prepare(String appearance) throws CommandSyntaxException {
        CompoundTag tag = PreviewEntityLoader.parse(appearance);
        for (String key : new String[]{"id", "UUID", "UUIDMost", "UUIDLeast", "Pos", "Motion", "Rotation",
                "Passengers", "RootVehicle", "Dimension", "PortalCooldown", "FallDistance", "Fire", "Air",
                "OnGround", "HurtTime", "HurtByTimestamp", "DeathTime", "Invulnerable"}) tag.remove(key);
        return tag;
    }
}
