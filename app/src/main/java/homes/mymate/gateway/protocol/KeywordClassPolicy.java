// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Per-class keyword handling policy (Android issue {@code #40}, root cause half 1).
 *
 * <p>Until this class existed the gateway could not tell a direct command word from a wake word:
 * only {@code retreat_words} were sent to it, so every other hit was handled as a wake
 * ({@code assistantState="listening"}, {@code onVoiceTurnStarted()}, preroll flush). On the R1
 * that paused the stock Bluetooth player on 「暂停播放」 and left the gateway in {@code listening}
 * until an unrelated state change, because Core does not change state for a direct command.
 *
 * <p>Contract v0.33 (Core): a gateway that declares the {@code kws_intents} capability receives the
 * deployed word&rarr;intent map as {@code [word, intent]} pairs and tags every {@code keyword}
 * fact with the {@code class} it derived from that map. The class is a declaration, not a
 * decision: Core still resolves the intent from its own table.
 *
 * <p>Wire vocabulary (exactly the values Core parses; anything else would only be logged there):
 * <ul>
 *   <li>{@code wake} &mdash; intent {@code wake}: today's wake path.</li>
 *   <li>{@code shortcut} &mdash; intents {@code pause} / {@code continue} / {@code next} /
 *       {@code stop}: Core executes it directly; the gateway changes nothing locally.</li>
 *   <li>{@code retreat} &mdash; intent {@code retreat}, known from the deployed intents map.</li>
 *   <li>{@code exit} &mdash; the gateway's own name for a word of its local-exit set when no
 *       intents map covers it; Core normalizes it to {@code retreat} (it is the same set).</li>
 * </ul>
 * A word with no known intent carries no {@code class} at all (the field is additive).
 */
public final class KeywordClassPolicy {

    public static final String CLASS_WAKE = "wake";
    public static final String CLASS_SHORTCUT = "shortcut";
    public static final String CLASS_RETREAT = "retreat";
    public static final String CLASS_EXIT = "exit";

    public static final String INTENT_WAKE = "wake";
    public static final String INTENT_RETREAT = "retreat";
    public static final String INTENT_PAUSE = "pause";
    public static final String INTENT_CONTINUE = "continue";
    public static final String INTENT_NEXT = "next";
    public static final String INTENT_STOP = "stop";

    private KeywordClassPolicy() {
    }

    /** Wire class for a Core reflex intent; {@code null} when the intent is absent or unknown. */
    public static String classForIntent(String intent) {
        if (intent == null) {
            return null;
        }
        String i = intent.trim().toLowerCase(Locale.US);
        if (INTENT_WAKE.equals(i)) {
            return CLASS_WAKE;
        }
        if (INTENT_RETREAT.equals(i) || CLASS_EXIT.equals(i)) {
            return CLASS_RETREAT;
        }
        if (INTENT_PAUSE.equals(i) || INTENT_CONTINUE.equals(i) || INTENT_NEXT.equals(i)
                || INTENT_STOP.equals(i)) {
            return CLASS_SHORTCUT;
        }
        return null;
    }

    /** Intent string of a deployed word ({@code null} when the map does not know it), trimmed. */
    public static String intentForWord(String keyword, Map<String, String> intents) {
        if (keyword == null || intents == null || intents.isEmpty()) {
            return null;
        }
        String intent = intents.get(keyword.trim());
        if (intent == null) {
            return null;
        }
        String trimmed = intent.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Wire class of a hit. A retreat word known only through the local-exit set (no intents map)
     * is declared {@code exit}; the same word with a deployed {@code retreat} intent is declared
     * {@code retreat}. {@code null} means "this gateway does not know what the word means".
     */
    public static String classForHit(String keyword, Map<String, String> intents, boolean isExitWord) {
        String fromIntents = classForIntent(intentForWord(keyword, intents));
        if (fromIntents != null) {
            return fromIntents;
        }
        return isExitWord ? CLASS_EXIT : null;
    }

    /** Whether a wire class denotes a direct command word (no voice turn, Core executes it). */
    public static boolean isShortcutClass(String wireClass) {
        return CLASS_SHORTCUT.equals(wireClass);
    }

    /** Whether a wire class denotes a session-end word ({@code retreat} or its alias {@code exit}). */
    public static boolean isRetreatClass(String wireClass) {
        return CLASS_RETREAT.equals(wireClass) || CLASS_EXIT.equals(wireClass);
    }

    /**
     * Parse the {@code intents} value of a KWS deploy into a word&rarr;intent map.
     *
     * <p>Contract v0.33 shape is an array of {@code [word, intent]} pairs
     * ({@code Vec<(String, String)>}, enabled words only, table order). The other accepted shapes
     * cost nothing and keep a slightly different Core build interoperable: a JSON object
     * {@code {word: intent}}, an array of {@code {text, intent}} objects, and an array of
     * {@code "word\tintent"} lines. Blank words and intents are dropped. Never returns null.
     */
    public static Map<String, String> parseIntents(Object raw) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (raw == null) {
            return out;
        }
        if (raw instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) raw).entrySet()) {
                putIntent(out, String.valueOf(entry.getKey()), entry.getValue() == null
                        ? ""
                        : String.valueOf(entry.getValue()));
            }
            return out;
        }
        if (raw instanceof List) {
            for (Object item : (List<?>) raw) {
                if (item instanceof List) {
                    List<?> pair = (List<?>) item;
                    if (pair.size() >= 2) {
                        putIntent(out, String.valueOf(pair.get(0)), pair.get(1) == null
                                ? ""
                                : String.valueOf(pair.get(1)));
                    }
                } else if (item instanceof Map) {
                    Map<?, ?> obj = (Map<?, ?>) item;
                    Object word = obj.containsKey("text") ? obj.get("text") : obj.get("word");
                    putIntent(out, word == null ? "" : String.valueOf(word), obj.get("intent") == null
                            ? ""
                            : String.valueOf(obj.get("intent")));
                } else if (item instanceof String) {
                    String line = (String) item;
                    int tab = line.indexOf('\t');
                    if (tab > 0 && tab < line.length() - 1) {
                        putIntent(out, line.substring(0, tab), line.substring(tab + 1));
                    }
                }
            }
        }
        return out;
    }

    private static void putIntent(Map<String, String> out, String word, String intent) {
        String w = word == null ? "" : word.trim();
        String i = intent == null ? "" : intent.trim();
        if (!w.isEmpty() && !i.isEmpty()) {
            out.put(w, i);
        }
    }

    /** Read-only snapshot of a word&rarr;intent map. */
    public static Map<String, String> copyIntents(Map<String, String> intents) {
        if (intents == null || intents.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<String, String>(intents));
    }
}
