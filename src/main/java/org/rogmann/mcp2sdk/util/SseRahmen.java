package org.rogmann.mcp2sdk.util;

import java.util.ArrayList;
import java.util.List;

/**
 * The SSE frame of the pass-through: the payloads of a response body as {@code WebUiProxy}
 * delivers it.
 *
 * <p>{@code WebUiProxy} does not answer a request without streaming ({@code "stream": false})
 * with JSON in one piece either, but in the frame the web UI expects: a {@code data:} line with
 * the complete response object, then a {@code data:} line carrying only the
 * {@linkplain #ABSCHLUSS terminator mark} of the stream, and the trailing blank line the stream
 * ends with (the body ends in {@code \n\n}; see the non-streaming branch of {@code WebUiProxy}).
 * The mark is <b>not JSON</b>; whoever reads every {@code data:} payload as JSON fails on the last
 * line - although the model's answer is complete.</p>
 *
 * <p>Three things belong to a correct evaluator, and all three are here: skipping blank and
 * comment lines, joining the {@code data:} fields of <em>one</em> event with a line break (an SSE
 * field may span several lines - an indented JSON would otherwise be torn apart) and stopping at
 * the terminator mark instead of parsing it. A body that is not framed at all passes through
 * unchanged, because both shapes occur at this seam.</p>
 *
 * <p><b>Why a separate class.</b> The evaluators used to build the frame each on their own
 * ({@code chat/LlmLogProxy}, {@code agent/SubAgentRunner}, {@code acp/AcpChat}), and the recurring
 * mistakes - a forgotten terminator mark, a multi-line payload torn apart, a frame parsed as if it
 * were JSON - are the reason for one shared implementation. The class lives in {@code util} next to
 * {@link BoundedText} so that {@code agent} and {@code acp} need not reach into {@code chat} -
 * that is the package that writes the frame.</p>
 */
public final class SseRahmen {

    /** Prefix of a data line. */
    private static final String PREFIX_DATA = "data:";

    /** Prefix of an event name; the field carries no payload. */
    private static final String PREFIX_EVENT = "event:";

    /**
     * The terminator mark of the stream: the last {@code data:} payload is not JSON but this word
     * in square brackets. Public because the pass-through writes the frame as well and tests have
     * to be able to rebuild it.
     */
    public static final String ABSCHLUSS = "[DONE]";

    private SseRahmen() {
    }

    /**
     * Tells whether a response body is an SSE frame rather than JSON in one piece.
     *
     * @param body a response body (may be null)
     * @return true if the body is an SSE frame and not JSON in one piece
     */
    public static boolean istRahmen(String body) {
        if (body == null) {
            return false;
        }
        String text = body.stripLeading();
        return text.startsWith(PREFIX_DATA) || text.startsWith(PREFIX_EVENT);
    }

    /**
     * Reads the payload of a single line.
     *
     * <p>Exactly <em>one</em> space after the field name is dropped, everything else belongs to the
     * value (SSE specification). Otherwise an indented JSON spread over several {@code data:} lines
     * would lose its indentation. The line terminator and the surrounding white space of the line
     * itself are not part of the value.</p>
     *
     * @param line a line of the stream (may be null)
     * @return the payload, or null if the line is not a data line
     */
    public static String nutzlast(String line) {
        if (line == null) {
            return null;
        }
        String stripped = line.stripLeading();
        if (!stripped.startsWith(PREFIX_DATA)) {
            return null;
        }
        String payload = stripped.substring(PREFIX_DATA.length()).stripTrailing();
        return payload.startsWith(" ") ? payload.substring(1) : payload;
    }

    /**
     * Tells whether a payload is the terminator mark of the stream.
     *
     * @param payload a payload
     * @return true if it is the terminator mark of the stream
     */
    public static boolean istAbschluss(String payload) {
        return payload != null && ABSCHLUSS.equals(payload.strip());
    }

    /**
     * Reads all payloads of a body in the order of the stream. Empty payloads, fields without data
     * content ({@code event:}, {@code id:}, {@code retry:}, comments) and the terminator mark are
     * omitted.
     *
     * <p>The {@code data:} fields of an event are joined with a line break so that a multi-line
     * (e.g. indented) JSON becomes one piece again. If the body is not a frame, the result is the
     * single payload (the stripped body).</p>
     *
     * @param body the response body (may be null)
     * @return the payloads, never null
     */
    public static List<String> nutzlasten(String body) {
        String text = body == null ? "" : body.strip();
        if (text.isEmpty()) {
            return List.of();
        }
        if (!istRahmen(text)) {
            return List.of(text);
        }
        List<String> payloads = new ArrayList<>();
        StringBuilder event = new StringBuilder();
        boolean open = false;
        for (String line : text.split("\n")) {
            if (line.isBlank()) {
                if (!sammle(payloads, event, open)) {
                    return List.copyOf(payloads);
                }
                event.setLength(0);
                open = false;
                continue;
            }
            String field = nutzlast(line);
            if (field == null) {
                continue;
            }
            if (open) {
                event.append('\n');
            }
            event.append(field);
            open = true;
        }
        sammle(payloads, event, open);
        return List.copyOf(payloads);
    }

    /**
     * Takes the collected event over into the list.
     *
     * @param payloads the list the event belongs to
     * @param event    the collected {@code data:} fields of the event
     * @param open     true if the event has seen at least one {@code data:} field
     * @return false if the terminator mark was read - the stream is over
     */
    private static boolean sammle(List<String> payloads, CharSequence event, boolean open) {
        if (!open) {
            return true;
        }
        String payload = event.toString().strip();
        if (payload.isEmpty()) {
            return true;
        }
        if (istAbschluss(payload)) {
            return false;
        }
        payloads.add(payload);
        return true;
    }
}
