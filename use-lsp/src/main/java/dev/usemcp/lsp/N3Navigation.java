package dev.usemcp.lsp;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;

import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.CallHierarchyOutgoingCall;
import org.eclipse.lsp4j.CallHierarchyOutgoingCallsParams;
import org.eclipse.lsp4j.CallHierarchyPrepareParams;

/**
 * The asynchronous shell of the call-hierarchy requests (task N3): builds the
 * {@link RefsWorld} for the request's document on a worker thread and hands it to
 * {@link CallsProvider}. Any failure is an empty answer, never an error.
 */
final class N3Navigation {

    private final Executor workers;
    private final Function<String, RefsWorld> worlds;

    N3Navigation(Executor workers, Function<String, RefsWorld> worlds) {
        this.workers = workers;
        this.worlds = worlds;
    }

    private <T> CompletableFuture<List<T>> run(String uri, Function<RefsWorld, List<T>> f) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                RefsWorld w = worlds.apply(uri);
                return w == null ? List.<T>of() : f.apply(w);
            } catch (Throwable t) {
                return List.<T>of();
            }
        }, workers);
    }

    CompletableFuture<List<CallHierarchyItem>> prepare(CallHierarchyPrepareParams p) {
        String uri = p.getTextDocument().getUri();
        return run(uri, w -> CallsProvider.prepare(w, uri, p.getPosition()));
    }

    CompletableFuture<List<CallHierarchyIncomingCall>> incoming(CallHierarchyIncomingCallsParams p) {
        return run(p.getItem().getUri(), w -> CallsProvider.incoming(w, p.getItem()));
    }

    CompletableFuture<List<CallHierarchyOutgoingCall>> outgoing(CallHierarchyOutgoingCallsParams p) {
        return run(p.getItem().getUri(), w -> CallsProvider.outgoing(w, p.getItem()));
    }
}
