package dev.usemcp.lsp;

import org.eclipse.lsp4j.jsonrpc.services.JsonNotification;
import org.eclipse.lsp4j.services.LanguageClient;

/**
 * The USE language client contract: the standard {@link LanguageClient} plus the
 * custom {@code use/liveStatus} notification (task L3), which the server pushes
 * so an editor can show a spinner and a one-line summary while a saved
 * {@code .soil} scenario runs live against its model.
 *
 * <p>The payload is a {@link LiveStatus}:
 * {@code {uri, state, statements, violated, refused, millis}} where {@code state}
 * is one of {@code running}, {@code done}, {@code cancelled} or {@code skipped}.
 * Documented in {@code use-lsp/README.md}.
 */
public interface UseLanguageClient extends LanguageClient {

    @JsonNotification("use/liveStatus")
    void liveStatus(LiveStatus params);

    /**
     * The optional N5 observer-feed mirror (tier 2). When the observer feed is
     * enabled, each published envelope is also sent as this custom notification,
     * so a client that declared it can display model/invariant/state changes
     * without opening the loopback WebSocket. Clients that do not know it ignore
     * it; the notification is only sent when {@code observer.enabled} is true, so
     * a client never sees it with the feed off. The parameter is the same
     * versioned envelope the WebSocket carries ({@code version, seq, hash, kind,
     * timestamp, payload}); see {@code use-lsp/README.md}.
     */
    @JsonNotification("use/observerEvent")
    void observerEvent(Object params);
}
