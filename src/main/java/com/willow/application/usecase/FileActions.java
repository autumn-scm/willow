package com.willow.application.usecase;

import com.willow.domain.model.FileChange;
import com.willow.domain.model.ModelOutputRejectedException;

import java.util.Locale;
import java.util.Map;

/** Reads the file action a model names, accepting the common synonyms for the three real ones. */
final class FileActions {

    private static final int MAX_SHOWN_CHARS = 40;
    private static final Map<String, FileChange.Action> ALIASES = Map.ofEntries(
            Map.entry("CREATE", FileChange.Action.CREATE),
            Map.entry("ADD", FileChange.Action.CREATE),
            Map.entry("NEW", FileChange.Action.CREATE),
            Map.entry("CREATED", FileChange.Action.CREATE),
            Map.entry("UPDATE", FileChange.Action.UPDATE),
            Map.entry("MODIFY", FileChange.Action.UPDATE),
            Map.entry("MODIFIED", FileChange.Action.UPDATE),
            Map.entry("EDIT", FileChange.Action.UPDATE),
            Map.entry("CHANGE", FileChange.Action.UPDATE),
            Map.entry("PATCH", FileChange.Action.UPDATE),
            Map.entry("REPLACE", FileChange.Action.UPDATE),
            Map.entry("UPDATED", FileChange.Action.UPDATE),
            Map.entry("DELETE", FileChange.Action.DELETE),
            Map.entry("REMOVE", FileChange.Action.DELETE),
            Map.entry("DELETED", FileChange.Action.DELETE));

    private static final java.util.Set<String> UNCHANGED = java.util.Set.of(
            "UNCHANGED", "NONE", "NO_CHANGE", "NOCHANGE", "NO CHANGE", "SKIP", "KEEP", "NOOP", "NO_OP");

    private FileActions() {
    }

    /** Whether the model used the action to say the file needs no change ("UNCHANGED", "NONE", "SKIP"). */
    static boolean meansUnchanged(String action) {
        return action != null && UNCHANGED.contains(action.strip().toUpperCase(Locale.ROOT));
    }

    /** @param who what answered, for the error ("Fixing model", "The planning model") */
    static FileChange.Action parse(String action, String who) {
        String normalized = action == null ? "" : action.strip().toUpperCase(Locale.ROOT);
        FileChange.Action parsed = ALIASES.get(normalized);
        if (parsed == null) {
            String shown = normalized.length() > MAX_SHOWN_CHARS ? normalized.substring(0, MAX_SHOWN_CHARS) : normalized;
            throw new ModelOutputRejectedException(who + " used an unsupported file action ("
                    + (shown.isEmpty() ? "none given" : "\"" + shown + "\"")
                    + "); the action must be exactly CREATE, UPDATE or DELETE");
        }
        return parsed;
    }
}
