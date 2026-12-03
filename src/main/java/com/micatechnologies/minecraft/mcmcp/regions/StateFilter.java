package com.micatechnologies.minecraft.mcmcp.regions;

import javax.annotation.Nullable;

/**
 * Which cells a bulk {@code server_target} accept takes, by what the target wanted and what the world
 * holds: {@code {want: "csm:kiddesmoke*", is: "csm:kiddesmoke*"}}.
 *
 * <p>A pattern is a block id with {@code *} for any run of characters. A pattern with no {@code [} is
 * matched against the id alone, so {@code csm:panel} takes every state of the block; one with {@code [}
 * is matched against the whole state text. A missing pattern takes anything. No Minecraft class.
 */
public final class StateFilter {

    @Nullable
    private final String want;
    @Nullable
    private final String is;

    public StateFilter(@Nullable String want, @Nullable String is) {
        this.want = blank(want) ? null : want.trim();
        this.is = blank(is) ? null : is.trim();
    }

    private static boolean blank(@Nullable String text) {
        return text == null || text.trim().isEmpty();
    }

    /** Whether a cell the target wants as {@code wantState} and the world holds as {@code isState} passes. */
    public boolean accepts(String wantState, @Nullable String isState) {
        return matches(want, wantState) && matches(is, isState);
    }

    /** Whether any pattern was given. */
    public boolean isEmpty() {
        return want == null && is == null;
    }

    static boolean matches(@Nullable String pattern, @Nullable String state) {
        if (pattern == null) {
            return true;
        }
        if (state == null) {
            return false;
        }
        String subject = pattern.indexOf('[') >= 0 ? state : idOf(state);
        return glob(pattern, subject);
    }

    static String idOf(String state) {
        int open = state.indexOf('[');
        return open < 0 ? state : state.substring(0, open);
    }

    /** {@code *} matches any run, everything else literally, case-insensitively. */
    static boolean glob(String pattern, String text) {
        String p = pattern.toLowerCase(java.util.Locale.ROOT);
        String t = text.toLowerCase(java.util.Locale.ROOT);
        int pi = 0;
        int ti = 0;
        int star = -1;
        int mark = 0;
        while (ti < t.length()) {
            if (pi < p.length() && p.charAt(pi) == '*') {
                star = pi++;
                mark = ti;
            }
            else if (pi < p.length() && p.charAt(pi) == t.charAt(ti)) {
                pi++;
                ti++;
            }
            else if (star >= 0) {
                pi = star + 1;
                ti = ++mark;
            }
            else {
                return false;
            }
        }
        while (pi < p.length() && p.charAt(pi) == '*') {
            pi++;
        }
        return pi == p.length();
    }
}
