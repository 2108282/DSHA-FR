package com.deepseekharness.app;

import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/** Thread-safe in-memory FIFO command approval state machine. */
public final class CommandApprovalQueue {
    public enum Category {
        DANGER_COMMAND, HOST_EXEC, STORAGE_MOUNT;

        public static Category parse(String raw) {
            if (raw == null || raw.trim().isEmpty()) return DANGER_COMMAND;
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            if ("danger_command".equals(normalized)) return DANGER_COMMAND;
            if ("host_exec".equals(normalized)) return HOST_EXEC;
            if ("storage_mount".equals(normalized)) return STORAGE_MOUNT;
            return null;
        }

        public boolean isPrivileged() {
            return this == HOST_EXEC || this == STORAGE_MOUNT;
        }

        public boolean allowsGlobalLease() {
            return this != STORAGE_MOUNT;
        }
    }

    public enum State {
        QUEUED, SHOWING, ALLOWED, DENIED, CANCELLED, QUEUE_TIMEOUT, CONFIRM_TIMEOUT,
        POLICY_BLOCKED, QUEUE_FULL, INVALID_REQUEST, CONFLICT, NOT_FOUND, FORBIDDEN,
        STOPPED, FAILED
    }

    public enum Decision { ALLOW_ONCE, ALLOW_CONVERSATION, ALLOW_GLOBAL, DENY }

    public interface Policy {
        boolean isBlocked(String command);
        boolean needsConfirmation(Request request);
        void grantGlobal();
        default void grantGlobal(Category category) { grantGlobal(); }
    }

    public static final class Request {
        public final String id;
        public final String command;
        public final CommandApprovalSource source;
        public final boolean force;
        public final boolean guarded;
        public final Category category;

        public Request(String id, String command, CommandApprovalSource source,
                       boolean force, boolean guarded) {
            this(id, command, source, force, guarded, Category.DANGER_COMMAND);
        }

        public Request(String id, String command, CommandApprovalSource source,
                       boolean force, boolean guarded, Category category) {
            this.id = id;
            this.command = command;
            this.source = source == null ? CommandApprovalSource.UNKNOWN : source;
            this.force = force;
            this.guarded = guarded;
            this.category = category == null ? Category.DANGER_COMMAND : category;
        }
    }

    public static final class Snapshot {
        public final Request request;
        public final State state;
        public final int queuePosition;

        private Snapshot(Request request, State state, int queuePosition) {
            this.request = request;
            this.state = state;
            this.queuePosition = queuePosition;
        }

        public boolean isTerminal() { return isTerminalState(state); }
    }

    private static final long MINUTE = 60_000L;
    public static final int DEFAULT_MAX_PENDING = 64;
    public static final int DEFAULT_MAX_RESULTS = 1024;
    public static final long DEFAULT_QUEUE_WAIT_MS = 10 * MINUTE;
    public static final long DEFAULT_DISPLAY_MS = 5 * MINUTE;
    public static final long DEFAULT_TERMINAL_RETENTION_MS = 10 * MINUTE;
    private static final Pattern ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]{24,128}");
    private static final Pattern OWNER_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,200}");

    private static final class Entry {
        final Request request;
        State state;
        final long queuedAt;
        long shownAt;
        long terminalAt;
        boolean consumed;

        Entry(Request request, State state, long now) {
            this.request = request;
            this.state = state;
            this.queuedAt = now;
            if (isTerminalState(state)) this.terminalAt = now;
        }
    }

    private final LongSupplier clock;
    private final Policy policy;
    private final int maxPending;
    private final long queueWaitMs;
    private final long displayMs;
    private final long terminalRetentionMs;
    private final int maxStoredResults;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();
    private final EnumMap<Category, Set<String>> conversationGrants = new EnumMap<>(Category.class);
    private String activeId;
    private boolean closed;

    public CommandApprovalQueue(LongSupplier clock, Policy policy) {
        this(clock, policy, DEFAULT_MAX_PENDING, DEFAULT_QUEUE_WAIT_MS, DEFAULT_DISPLAY_MS,
                DEFAULT_TERMINAL_RETENTION_MS, DEFAULT_MAX_RESULTS);
    }

    /** Configurable limits; maxStoredResults bounds pending and retained terminal records together. */
    public CommandApprovalQueue(LongSupplier clock, Policy policy, int maxPending,
                                long queueWaitMs, long displayMs, long terminalRetentionMs,
                                int maxStoredResults) {
        if (clock == null || policy == null) throw new IllegalArgumentException("clock and policy are required");
        if (maxPending < 1 || maxStoredResults < maxPending || queueWaitMs < 1
                || displayMs < 1 || terminalRetentionMs < 1) {
            throw new IllegalArgumentException("invalid queue limits");
        }
        this.clock = clock;
        this.policy = policy;
        this.maxPending = maxPending;
        this.queueWaitMs = queueWaitMs;
        this.displayMs = displayMs;
        this.terminalRetentionMs = terminalRetentionMs;
        this.maxStoredResults = maxStoredResults;
        for (Category category : Category.values()) {
            conversationGrants.put(category, new LinkedHashSet<>());
        }
    }

    public synchronized Snapshot submit(Request request) {
        long now = now();
        maintain(now);
        if (request == null || !isValid(request)) return snapshot(request, State.INVALID_REQUEST, -1);
        if (request.category.isPrivileged() && !request.source.hasConversation()) {
            return snapshot(request, State.FORBIDDEN, -1);
        }
        Entry existing = entries.get(request.id);
        if (existing != null) {
            return sameIdentity(existing.request, request)
                    ? snapshot(existing) : snapshot(request, State.CONFLICT, -1);
        }
        if (closed) return snapshot(request, State.STOPPED, -1);
        State policyState = assess(request);
        if (policyState == State.FAILED || policyState == State.POLICY_BLOCKED
                || policyState == State.ALLOWED || policyState == State.FORBIDDEN) {
            return insertTerminal(request, policyState, now);
        }
        if (isPendingFull() || entries.size() >= maxStoredResults) {
            return snapshot(request, State.QUEUE_FULL, -1);
        }
        Entry entry = new Entry(request, policyState, now);
        entries.put(request.id, entry);
        return snapshot(entry);
    }

    public synchronized Snapshot status(String id, String rootId, String sessionId) {
        long now = now();
        maintain(now);
        Entry entry = id == null ? null : entries.get(id);
        if (entry == null) return snapshot(null, State.NOT_FOUND, -1);
        if (!ownerMatches(entry.request, rootId, sessionId)) return snapshot(null, State.FORBIDDEN, -1);
        return snapshot(entry);
    }

    public synchronized Snapshot cancel(String id, String rootId, String sessionId) {
        long now = now();
        maintain(now);
        Entry entry = id == null ? null : entries.get(id);
        if (entry == null) return snapshot(null, State.NOT_FOUND, -1);
        if (!ownerMatches(entry.request, rootId, sessionId)) return snapshot(null, State.FORBIDDEN, -1);
        if (!isPendingState(entry.state)) return snapshot(entry);
        terminal(entry, State.CANCELLED, now);
        return snapshot(entry);
    }

    /** Activates the oldest queued request, unless an approval is already being shown. */
    public synchronized Request next() {
        long now = now();
        maintain(now);
        if (activeId != null) {
            Entry active = entries.get(activeId);
            return active == null ? null : active.request;
        }
        for (Entry entry : entries.values()) {
            if (entry.state != State.QUEUED) continue;
            State evaluated = assess(entry.request);
            if (evaluated == State.ALLOWED) {
                terminal(entry, State.ALLOWED, now);
                continue;
            }
            if (evaluated == State.POLICY_BLOCKED || evaluated == State.FAILED
                    || evaluated == State.FORBIDDEN) {
                terminal(entry, evaluated, now);
                continue;
            }
            entry.state = State.SHOWING;
            entry.shownAt = now;
            activeId = entry.request.id;
            return entry.request;
        }
        return null;
    }

    public synchronized Snapshot decide(String id, Decision decision) {
        long now = now();
        maintain(now);
        Entry entry = id == null ? null : entries.get(id);
        if (entry == null) return snapshot(null, State.NOT_FOUND, -1);
        if (entry.state != State.SHOWING || !entry.request.id.equals(activeId)) {
            return isTerminalState(entry.state) ? snapshot(entry) : snapshot(entry.request, State.CONFLICT, -1);
        }
        if (decision == null) return snapshot(entry.request, State.INVALID_REQUEST, -1);
        State hardCheck = checkBlocked(entry.request);
        if (hardCheck != null) {
            terminal(entry, hardCheck, now);
            return snapshot(entry);
        }
        if (decision == Decision.DENY) {
            terminal(entry, State.DENIED, now);
            return snapshot(entry);
        }
        if (decision == Decision.ALLOW_CONVERSATION) {
            String root = validConversationRoot(entry.request.source);
            if (root == null) return snapshot(entry.request, State.INVALID_REQUEST, -1);
            conversationGrants.get(entry.request.category).add(root);
        } else if (decision == Decision.ALLOW_GLOBAL) {
            if (!entry.request.category.allowsGlobalLease()) {
                return snapshot(entry.request, State.INVALID_REQUEST, -1);
            }
            try {
                policy.grantGlobal(entry.request.category);
            } catch (Throwable ignored) {
                terminal(entry, State.FAILED, now);
                return snapshot(entry);
            }
        }
        terminal(entry, State.ALLOWED, now);
        return snapshot(entry);
    }

    /** Cancels all queued/showing entries while retaining conversation grants. */
    public synchronized void cancelAll() {
        long now = now();
        for (Entry entry : entries.values()) if (isPendingState(entry.state)) terminal(entry, State.CANCELLED, now);
    }

    /** Cancels an exact session, or the root tree when sessionId is empty. */
    public synchronized void cancelOwner(String rootId, String sessionId) {
        boolean hasSession = sessionId != null && !sessionId.isEmpty();
        boolean hasRoot = rootId != null && !rootId.isEmpty();
        boolean bySession = hasSession && validOwner(sessionId)
                && (!hasRoot || validOwner(rootId));
        boolean byRoot = !hasSession && validOwner(rootId);
        if (!bySession && !byRoot) return;
        long now = now();
        for (Entry entry : entries.values()) {
            if (!isPendingState(entry.state)) continue;
            String requestRoot = root(entry.request);
            String requestSession = session(entry.request);
            if ((bySession && sessionId.equals(requestSession)
                    && (!hasRoot || rootId.equals(requestRoot)))
                    || (byRoot && rootId.equals(requestRoot))) {
                terminal(entry, State.CANCELLED, now);
            }
        }
    }

    public synchronized void shutdown() {
        long now = now();
        for (Entry entry : entries.values()) if (isPendingState(entry.state)) terminal(entry, State.STOPPED, now);
        for (Set<String> set : conversationGrants.values()) set.clear();
        activeId = null;
        closed = true;
    }

    /** Expires and re-evaluates queued entries without activating one. */
    public synchronized void tick() { maintain(now()); }

    public synchronized boolean isConversationGranted(String rootId) {
        return isConversationGranted(Category.DANGER_COMMAND, rootId);
    }

    public synchronized boolean isConversationGranted(Category category, String rootId) {
        if (category == null || !validConversationId(rootId)) return false;
        Set<String> grants = conversationGrants.get(category);
        return grants != null && grants.contains(rootId);
    }

    public synchronized void revokeConversationGrants(Category category) {
        if (category == null) return;
        Set<String> grants = conversationGrants.get(category);
        if (grants != null) grants.clear();
    }

    /** Verifies an approved STORAGE_MOUNT request belongs to owner and consumes it once. */
    public synchronized boolean consumeApprovedStorageRequest(String id, String rootId, String sessionId) {
        long now = now();
        maintain(now);
        if (id == null || id.isEmpty()) return false;
        if (!validConversationId(rootId) || !validConversationId(sessionId)) return false;
        Entry entry = entries.get(id);
        if (entry == null || entry.request.category != Category.STORAGE_MOUNT) return false;
        if (entry.state != State.ALLOWED || entry.consumed) return false;
        if (!ownerMatches(entry.request, rootId, sessionId)) return false;
        entry.consumed = true;
        return true;
    }

    public synchronized Snapshot peekActive() {
        maintain(now());
        if (activeId == null) return null;
        Entry entry = entries.get(activeId);
        return entry == null ? null : snapshot(entry);
    }

    private void maintain(long now) {
        pruneTerminals(now);
        if (activeId != null) {
            Entry active = entries.get(activeId);
            if (active == null || active.state != State.SHOWING) activeId = null;
            else if (elapsed(now, active.shownAt, displayMs)) terminal(active, State.CONFIRM_TIMEOUT, now);
            else {
                State blocked = checkBlocked(active.request);
                if (blocked != null) terminal(active, blocked, now);
            }
        }
        for (Entry entry : entries.values()) {
            if (entry.state != State.QUEUED) continue;
            if (elapsed(now, entry.queuedAt, queueWaitMs)) {
                terminal(entry, State.QUEUE_TIMEOUT, now);
                continue;
            }
            State evaluated = assess(entry.request);
            if (evaluated == State.ALLOWED) terminal(entry, State.ALLOWED, now);
            else if (evaluated == State.POLICY_BLOCKED || evaluated == State.FAILED
                    || evaluated == State.FORBIDDEN) terminal(entry, evaluated, now);
        }
    }

    private State assess(Request request) {
        if (request.category.isPrivileged() && !request.source.hasConversation()) {
            return State.FORBIDDEN;
        }
        State blocked = checkBlocked(request);
        if (blocked != null) return blocked;
        if (request.force) return State.QUEUED;
        String root = validConversationRoot(request.source);
        Set<String> grants = conversationGrants.get(request.category);
        if (root != null && grants != null && grants.contains(root)) return State.ALLOWED;
        try {
            return policy.needsConfirmation(request) ? State.QUEUED : State.ALLOWED;
        } catch (Throwable ignored) {
            return State.FAILED;
        }
    }

    private State checkBlocked(Request request) {
        if (request.category == Category.STORAGE_MOUNT) return null;
        try {
            return policy.isBlocked(request.command) ? State.POLICY_BLOCKED : null;
        } catch (Throwable ignored) {
            return State.FAILED;
        }
    }

    private Snapshot insertTerminal(Request request, State state, long now) {
        if (entries.size() >= maxStoredResults) return snapshot(request, State.QUEUE_FULL, -1);
        Entry entry = new Entry(request, state, now);
        entries.put(request.id, entry);
        return snapshot(entry);
    }

    private boolean isPendingFull() {
        int count = 0;
        for (Entry entry : entries.values()) if (isPendingState(entry.state)) count++;
        return count >= maxPending;
    }

    private void terminal(Entry entry, State state, long now) {
        entry.state = state;
        entry.terminalAt = now;
        if (entry.request.id.equals(activeId)) activeId = null;
    }

    private void pruneTerminals(long now) {
        Iterator<Map.Entry<String, Entry>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            Entry entry = iterator.next().getValue();
            if (isTerminalState(entry.state) && elapsed(now, entry.terminalAt, terminalRetentionMs)) iterator.remove();
        }
    }

    private Snapshot snapshot(Entry entry) {
        if (entry == null) return snapshot(null, State.NOT_FOUND, -1);
        int position = -1;
        if (entry.state == State.SHOWING) position = 0;
        else if (entry.state == State.QUEUED) {
            position = 1;
            for (Entry candidate : entries.values()) {
                if (candidate == entry) break;
                if (candidate.state == State.QUEUED) position++;
            }
        }
        return snapshot(entry.request, entry.state, position);
    }

    private static Snapshot snapshot(Request request, State state, int position) {
        return new Snapshot(request, state, position);
    }

    private static boolean isValid(Request request) {
        return request.id != null && ID_PATTERN.matcher(request.id).matches()
                && request.command != null && !request.command.trim().isEmpty()
                && request.command.getBytes(StandardCharsets.UTF_8).length <= 64 * 1024
                && validOwnerOrEmpty(root(request)) && validOwnerOrEmpty(session(request));
    }

    private static boolean sameIdentity(Request first, Request second) {
        return first.command.equals(second.command)
                && first.category == second.category
                && root(first).equals(root(second))
                && session(first).equals(session(second))
                && first.force == second.force && first.guarded == second.guarded;
    }

    private static boolean ownerMatches(Request request, String rootId, String sessionId) {
        return validOwnerOrEmpty(rootId) && validOwnerOrEmpty(sessionId)
                && root(request).equals(rootId) && session(request).equals(sessionId);
    }

    private static boolean validOwnerOrEmpty(String value) {
        return value != null && (value.isEmpty() || validOwner(value));
    }

    private static boolean validOwner(String value) {
        return value != null && !value.isEmpty() && value.length() <= 200 && !containsControl(value);
    }

    private static boolean validConversationId(String value) {
        return value != null && OWNER_PATTERN.matcher(value).matches();
    }

    private static String validConversationRoot(CommandApprovalSource source) {
        if (source == null) return null;
        String root = source.getRootSessionId();
        String session = source.getSessionId();
        return validConversationId(root) && validConversationId(session) ? root : null;
    }

    private static boolean containsControl(String value) {
        for (int i = 0; i < value.length(); i++) if (Character.isISOControl(value.charAt(i))) return true;
        return false;
    }

    private static String root(Request request) {
        String value = request.source == null ? "" : request.source.getRootSessionId();
        return value == null ? "" : value;
    }

    private static String session(Request request) {
        String value = request.source == null ? "" : request.source.getSessionId();
        return value == null ? "" : value;
    }

    private static boolean isPendingState(State state) { return state == State.QUEUED || state == State.SHOWING; }

    private static boolean isTerminalState(State state) {
        return state != State.QUEUED && state != State.SHOWING;
    }

    private static boolean elapsed(long now, long start, long timeout) {
        return now >= start && now - start >= timeout;
    }

    private long now() { return clock.getAsLong(); }
}
