package com.apple.android.music.player;

import android.app.Application;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Html;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class VivoCarLyrics {
    private static final String BUILD_MARKER = "vivo-car-cn-track-r60-1614-2026-12-01";
    private static final String TITLE_LOG_TAG = "VivoCarTitle";
    /** Lyric delivery logging: one info line per whole-LRC publish, replay or load failure. */
    private static final String LYRIC_LOG_TAG = "VivoCarLyric";
    private static final boolean LYRIC_DEBUG = true;
    /** Per-track title/artist logging (IDs and names); release builds keep only errors. */
    private static final boolean TITLE_DEBUG = false;
    private static final String TITLE_PROFILE = "cn_v1";
    private static final String TITLE_LANGUAGE = "zh-CN";
    private static final String ATOMIC_ACTION_KEY = "vivomusicmix.meida.extra.key.action";
    private static final String ATOMIC_LRC_CHANGE = "vivomusicmix.extra.lrc_change";
    private static final String ATOMIC_MEDIA_ID = "vivomusicmix.extra.key.meidia_id";
    private static final String ATOMIC_LYRIC = "vivomusicmix.extra.key.lyric";
    private static final String ATOMIC_SUPPORT_EVENTS = "vivomusicmix.media.metadata.support_event";
    private static final String PUBLIC_DURATION = "android.media.metadata.DURATION";
    private static final String ATOMIC_CONTROLLER_PACKAGE = "com.vivo.musicwidgetmix";
    private static final String PUBLIC_MEDIA_ID = "android.media.metadata.MEDIA_ID";
    private static final String APPLE_MEDIA_ID = "com.apple.android.music.playback.metadata.METADATA_KEY_MEDIA_ID";
    private static final String APPLE_QUEUE_ID = "com.apple.android.music.playback.metadata.ITEM_QUEUE_ID";

    private static final int STATUS_SUCCESS = 0;
    private static final int STATUS_NO_LYRICS = 1;
    private static final int STATUS_LOADING = 2;
    private static final int STATUS_FAILED = 3;
    private static final int MAX_LOAD_ATTEMPTS = 40;
    private static final long LOAD_RETRY_MS = 150L;
    private static final long LYRICS_RESULT_TIMEOUT_MS = 15000L;
    private static final long LINE_POLL_MS = 250L;
    private static final long[] METADATA_REAPPLY_DELAYS_MS = {150L, 600L, 1500L, 3000L};
    private static final long[] ATOMIC_REPLAY_DELAYS_MS = {1000L, 2000L, 4000L, 8000L, 15000L};
    private static final long[] ATOMIC_CONNECT_REPLAY_DELAYS_MS = {150L, 1000L, 2000L};
    /**
     * Whole-LRC heartbeat. 车联 only re-parses a payload whose string differs from the last one it
     * saw (jg/e.h0), and it resets that marker on every MediaMetadata update, so a shorter
     * heartbeat is what lets a head unit that attached mid-track - or whose lyric view was reset -
     * catch up instead of waiting half a minute. Kept a single binder write.
     */
    private static final long ATOMIC_KEEPALIVE_MS = 8000L;
    /** Zero-width space: makes two otherwise identical heartbeat payloads distinct strings. */
    private static final String LRC_HEARTBEAT_MARK = "\u200b";
    private static final long ATOMIC_ACTION_CLEAR_MS = 750L;
    private static final long ATOMIC_LYRIC_SUPPORT_EVENT = 8L;
    /**
     * Seek / time-info capability bit. Atomic's SeekBarLayout only renders position, duration
     * and an enabled thumb when {@code (support_event & 16) == 16} AND duration > 0
     * (MusicWidgetManager.isSupportSeek / isSupportTimeInfo). Its generic MediaSession
     * controller sets this bit itself from PlaybackState ACTION_SEEK_TO, but the cooperation
     * controller (c0, selected once our manifest advertises the vivo service action) trusts
     * the app-published value verbatim. Without this bit the widget shows "--:--" no matter
     * what METADATA_KEY_DURATION says.
     */
    private static final long ATOMIC_SEEK_SUPPORT_EVENT = 16L;
    /**
     * Favorite capability bit. Atomic's MusicControlPanelView.isFavoriteEnable() and f5/w0 field t
     * read {@code (support_event & 64) == 64} before showing the 收藏 entry. r55 mislabeled this
     * as the playlist bit; the real playlist channel is the MediaBrowser browse handled by
     * {@link #vivoBrowseChildren}.
     */
    private static final long ATOMIC_FAVORITE_SUPPORT_EVENT = 64L;
    /**
     * Baseline Atomic Player capability bits. Atomic's own getSupportEvent() falls back to 7
     * (bits 1|2|4) whenever it cannot query an app's vivo service, so 7 is what it assumes for
     * an ordinary cooperating player. Publishing only the lyric bit would report 8, which
     * actively declares those three baseline capabilities as unsupported.
     */
    private static final long ATOMIC_BASELINE_SUPPORT_EVENTS = 7L;
    /**
     * Current-list tab bit. f5/w0.k0()/Z() set the tab enabled flag from
     * {@code b1.a(pkg) & 256}, and for an unlisted package b1.a returns this support_event, so
     * without the bit MusicPlayPanel.onListIconClicked ignores the tap. Favorites (512) and local
     * (1024) stay off: Apple Music has no list to serve for them.
     */
    private static final long ATOMIC_CURRENT_LIST_SUPPORT_EVENT = 256L;
    private static final String ATOMIC_CURRENT_LIST = "vivomusicmix_current_list";
    private static final String ATOMIC_LIST_KEY = "vivomusicmix_key_list";

    /**
     * Diagnostic build switch. Set true to prefix Atomic lyric payloads with probe lines.
     * All diagnostic paths are compiled in but gated here so the release build stays clean.
     */
    private static final boolean DIAGNOSTIC_MODE = false;
    private static volatile String sessionProbeDiag = "";
    private static volatile long sessionProbeGeneration = -1L;
    private static volatile String atomicConnectDiag = "conn=n";
    private static volatile long trackStartUptime = 0L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicLong GENERATION = new AtomicLong();
    private static final AtomicLong ATOMIC_EVENT_SEQUENCE = new AtomicLong();
    private static final AtomicLong ATOMIC_STATE_SEQUENCE = new AtomicLong();
    private static final AtomicLong HEARTBEAT_SEQUENCE = new AtomicLong();
    private static final Object STATE_LOCK = new Object();
    private static final Pattern LRC_TIME = Pattern.compile("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?\\]");
    /**
     * LRC ID/header tag, e.g. [ti:x], [ar:x], [offset:+120]. Anchored to the whole row, so it is
     * only dropped when the row is nothing but one or more tags - a lyric that merely contains
     * bracketed text is left alone.
     */
    private static final Pattern LRC_META_TAG = Pattern.compile(
            "(?:\\[[A-Za-z]{1,10}(?:-[A-Za-z0-9]+)?:[^\\]]*\\])+");
    /** Inline time tokens: LRC stamps and TTML word-level {@code <mm:ss.cc>} stamps. */
    private static final Pattern INLINE_TIME = Pattern.compile(
            "\\[\\d{1,3}:\\d{1,2}(?:[.:]\\d{1,3})?\\]|<\\d{1,3}:\\d{1,2}(?:[.:]\\d{1,3})?>");
    /** Plain spaces and tabs only: NBSP and the ideographic space are legitimate lyric spacing. */
    private static final Pattern WHITESPACE_RUN = Pattern.compile("[ \\t]+");
    /**
     * 车联's LRC reader (ub.e) only accepts one or two minute digits, so a stamp at or beyond
     * 100 minutes yields no time token at all and its row is dropped from the parsed lyrics -
     * and once no row parses, the reader falls back to handing every raw row, prefix included,
     * to the head unit. {@link #formatTime} clamps each stamp to this ceiling; the timeline
     * itself is left untouched so sync spacing and the cluster stay intact.
     */
    private static final long LRC_MAX_MILLIS = 99L * 60000L + 59L * 1000L + 990L;
    /**
     * Every row - the last one included - is terminated with CRLF. 车联's LRC reader (ub.e)
     * splits the payload on '\n' and then strips a trailing '\r' while extracting a row's text;
     * a row without that '\r' loses its last character, and a one-character row becomes empty
     * and is dropped outright. Once every row is empty the reader falls back to "all rows are
     * raw", which is exactly how a literal {@code [mm:ss.cc]} prefix reaches a screen. Real LRC
     * files are CRLF, so every parser fed by this payload already expects this form.
     */
    private static final String LRC_ROW_SEPARATOR = "\r\n";
    private static final LyricsState EMPTY_LYRICS = new LyricsState(
            new long[0], new String[0], "", new long[0], new String[0], "");
    private static final TitleCorrectionState TITLE_STATE = new TitleCorrectionState();
    private static final Object TITLE_LOCK = new Object();
    private static final long TITLE_TIMEOUT_MS = 15000L;
    private static long titleBindingGeneration = -1L;
    private static long titleRebindGeneration = -1L;
    private static String reboundTitle = "";
    private static String reboundArtist = "";
    private static WeakReference<Object> reboundTitleItem = new WeakReference<Object>(null);
    private static WeakReference<Object> reboundTitleBinding = new WeakReference<Object>(null);
    private static Object titleSourceQueue;
    private static boolean titleEntryLogged;
    private static final ExecutorService TITLE_IO = Executors.newSingleThreadExecutor(
            new ThreadFactory() {
                @Override public Thread newThread(Runnable task) {
                    Thread thread = new Thread(task, "VivoCarTitleCache");
                    thread.setDaemon(true);
                    return thread;
                }
            });
    private static TitleCacheStore titleCacheStore;
    private static final Set<String> PREFETCH_PENDING = new LinkedHashSet<String>();
    private static final Set<String> PREFETCH_SEEN = new HashSet<String>();
    private static final Object PREFETCH_LOCK = new Object();
    private static boolean prefetchScheduled;
    /** IDs that a complete cn -> tw -> hk lookup did not find; not retried until expiry. */
    private static final long CATALOG_MISS_TTL_MS = 6L * 60L * 60L * 1000L;
    private static final int CATALOG_MISS_LIMIT = 4096;
    private static final LinkedHashMap<String, Long> CATALOG_MISSES =
            new LinkedHashMap<String, Long>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > CATALOG_MISS_LIMIT;
                }
            };
    private static final int SONG_PROBE_CONTENT_TYPE = 1;
    private static final int SONG_PROBE_KIND = 2;
    private static final int SONG_PROBE_PLAY_PARAMS = 4;
    private static final int SONG_PROBE_ATTRIBUTES = 8;
    private static final java.util.concurrent.ConcurrentHashMap<Class<?>, Integer> SONG_PROBES =
            new java.util.concurrent.ConcurrentHashMap<Class<?>, Integer>();
    private static final Map<String, TitleCorrectionState.TrackInfo> PENDING_TRACK_WRITES =
            new LinkedHashMap<String, TitleCorrectionState.TrackInfo>();
    private static boolean trackWriteScheduled;
    private static final Executor MAIN_EXECUTOR = new Executor() {
        @Override public void execute(Runnable task) {
            MAIN.post(task);
        }
    };
    private static final Set<WeakReference<Object>> ACTIVE_CONTROLLERS =
            Collections.synchronizedSet(new HashSet<WeakReference<Object>>());
    private static final java.util.concurrent.atomic.AtomicLong REFRESH_SEQUENCE =
            new java.util.concurrent.atomic.AtomicLong();

    private static final java.util.concurrent.ConcurrentHashMap<String, Method> METHOD_CACHE =
            new java.util.concurrent.ConcurrentHashMap<String, Method>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Field> FIELD_CACHE =
            new java.util.concurrent.ConcurrentHashMap<String, Field>();
    private static final Method NO_SUCH_METHOD_MARKER;
    private static final Field NO_SUCH_FIELD_MARKER;
    static {
        TITLE_STATE.setCacheNamespace(TITLE_PROFILE);
        Method dummyMethod = null;
        Field dummyField = null;
        try {
            dummyMethod = Object.class.getMethod("toString");
            dummyField = Boolean.class.getField("TRUE");
        } catch (Throwable ignored) {}
        NO_SUCH_METHOD_MARKER = dummyMethod;
        NO_SUCH_FIELD_MARKER = dummyField;
    }

    private static volatile Object currentManager;
    private static volatile String currentTrackKey = "";
    private static volatile long currentExpectedQueueId = -1L;
    private static volatile Object currentPlaybackItem;
    private static long currentPlaybackItemGeneration = -1L;
    private static volatile LyricsState lyricsState = EMPTY_LYRICS;
    private static String lastLine;
    private static String lastClusterLine;
    private static String lastWhole;
    private static int lastStatus = Integer.MIN_VALUE;
    private static String metadataWhole;
    private static int metadataStatus = Integer.MIN_VALUE;
    private static volatile Object currentQueueItem;
    private static volatile WeakReference<Object> currentTitleBinding = new WeakReference<Object>(null);
    private static volatile WeakReference<Object> currentTitleItem = new WeakReference<Object>(null);
    private static volatile long lastKnownDuration = 0L;
    private static boolean publishQueued;
    private static long pendingGeneration = -1L;
    private static Object pendingManager;
    private static boolean pendingForceMetadata;
    private static boolean pendingAtomicPublish;
    private static long activeLoadGeneration = -1L;
    private static Object activeLoadManager;
    private static int loadRetryCount;
    private static String currentAtomicMediaId = "";
    private static long currentAtomicMediaIdGeneration = -1L;
    private static String atomicWhole;
    private static int atomicStatus = Integer.MIN_VALUE;

    private VivoCarLyrics() {
    }

    private static final class LyricsState {
        final long[] times;
        final String[] texts;
        final String whole;
        final long[] clusterTimes;
        final String[] clusterTexts;
        final String clusterWhole;

        LyricsState(long[] times, String[] texts, String whole,
                    long[] clusterTimes, String[] clusterTexts, String clusterWhole) {
            this.times = times;
            this.texts = texts;
            this.whole = whole;
            this.clusterTimes = clusterTimes;
            this.clusterTexts = clusterTexts;
            this.clusterWhole = clusterWhole;
        }
    }

    /** Adds Atomic lyric capability and duration before Apple Music publishes its native MediaItem. */
    public static void onNativeMediaItem(Object mediaItem) {
        try {
            if (advertiseAtomicLyricSupport(mediaItem) && lastKnownDuration > 0L) {
                Object metadata = getFieldValue(mediaItem, "d");
                if (metadata != null) {
                    Bundle extras = getMetadataExtras(metadata);
                    if (extras != null && !extras.containsKey(PUBLIC_DURATION)) {
                        extras.putLong(PUBLIC_DURATION, lastKnownDuration);
                    }
                }
            }
            applyTitleCorrection(mediaItem);
        } catch (Throwable ignored) {
        }
    }

    public static void onCurrentItemChanged(Object playbackManager, Object newQueueItem) {
        try {
            if (TITLE_DEBUG) Log.w(TITLE_LOG_TAG, "current-item callback " + BUILD_MARKER);
            long generation = GENERATION.incrementAndGet();
            currentManager = playbackManager;
            currentQueueItem = newQueueItem;
            currentTrackKey = queueKey(newQueueItem);
            long itemDur = extractDurationFromItem(newQueueItem);
            if (itemDur > 0L) {
                lastKnownDuration = itemDur;
            }
            // Keep lastKnownDuration across tracks: if the new item has no duration yet,
            // injecting the previous track's duration is better than injecting 0 or nothing.
            currentExpectedQueueId = longValue(invokeOptional(newQueueItem, "getPlaybackQueueId"), -1L);
            currentPlaybackItem = null;
            beginTitleCorrection(playbackManager, newQueueItem);
            resetPublishCache();
            String mediaId = queueMediaId(newQueueItem);
            synchronized (STATE_LOCK) {
                if (!isCurrent(playbackManager, generation)) {
                    return;
                }
                currentAtomicMediaId = mediaId;
                currentAtomicMediaIdGeneration = generation;
            }
            publishAtomicClear(playbackManager, mediaId, generation);

            if (newQueueItem == null) {
                requestPublish(playbackManager, "", "-1", STATUS_NO_LYRICS, generation);
                return;
            }

            requestTitleCorrection();
            scheduleLoad(playbackManager, generation, currentExpectedQueueId, LOAD_RETRY_MS);
        } catch (Throwable ignored) {
        }
    }

    public static void onMetadataUpdated(Object playbackManager, Object queueItem) {
        try {
            String key = queueKey(queueItem);
            if (!key.isEmpty() && !key.equals(currentTrackKey)) {
                onCurrentItemChanged(playbackManager, queueItem);
                return;
            }
            long generation = GENERATION.get();
            long queueId = longValue(invokeOptional(queueItem, "getPlaybackQueueId"), -1L);
            if (queueId > 0L) {
                currentExpectedQueueId = queueId;
            }
            enrichTitleCorrection(playbackManager, queueItem);
            requestTitleCorrection();
            if (!metadataHasAtomicSupport(playbackManager, generation)) {
                scheduleMetadataReapply(playbackManager, generation);
            }
            replayWholeLyrics(playbackManager, generation);
            if (shouldReloadLyrics()) {
                scheduleLoad(playbackManager, generation, currentExpectedQueueId, LOAD_RETRY_MS);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Re-broadcasts the whole LRC on every MediaMetadata update.
     *
     * <p>车联 drops an lrc_change whose LRC string equals the last one it accepted (jg/e.h0), but
     * it resets that marker on every metadata update: its setMusicInfo path calls
     * {@code h0(player, metadata.LYRICS_WHOLE)} and the helper never writes that key, so the
     * marker becomes null. Re-broadcasting here is therefore never swallowed, and it is the only
     * path that revives a head unit whose lyric view was reset or that attached after the first
     * publish - replaying the identical string on the heartbeat alone would be dropped.
     */
    private static void replayWholeLyrics(Object manager, long generation) {
        String whole;
        int status;
        synchronized (STATE_LOCK) {
            if (!isCurrent(manager, generation)) {
                return;
            }
            whole = atomicWhole;
            status = atomicStatus;
        }
        if (status != STATUS_SUCCESS || whole == null || whole.isEmpty()) {
            return;
        }
        publishAtomicExtras(manager, "", resolveAtomicMediaId(manager, generation),
                whole, generation);
    }

    public static void onPlaybackError(Object playbackManager) {
        try {
            long generation = GENERATION.incrementAndGet();
            currentManager = playbackManager;
            String mediaId;
            synchronized (STATE_LOCK) {
                mediaId = currentAtomicMediaId;
            }
            currentExpectedQueueId = -1L;
            currentPlaybackItem = null;
            resetTitleCorrection(playbackManager);
            resetPublishCache();
            synchronized (STATE_LOCK) {
                if (!isCurrent(playbackManager, generation)) {
                    return;
                }
                currentAtomicMediaId = mediaId;
                currentAtomicMediaIdGeneration = generation;
            }
            requestPublish(playbackManager, "", "-1", STATUS_FAILED, generation);
            scheduleMetadataReapply(playbackManager, generation);
        } catch (Throwable ignored) {
        }
    }

    /** Substitutes only this view's title; r0(item) re-evaluates the same binding after a result. */
    public static CharSequence correctPlayerTitle(Object binding, Object item, CharSequence stock) {
        try {
            synchronized (TITLE_LOCK) {
                if (!titleEntryLogged) {
                    titleEntryLogged = true;
                    Log.w(TITLE_LOG_TAG, "player-title hook " + BUILD_MARKER
                            + " manager=" + (currentManager != null));
                }
                TITLE_STATE.setCacheNamespace(TITLE_PROFILE);
                TitleCorrectionState.Snapshot state = TITLE_STATE.snapshot();
                if (!isCurrentTitle(state) || !titleItemMatches(state, item)) {
                    if (currentTitleBinding.get() == binding) {
                        currentTitleBinding.clear();
                        currentTitleItem.clear();
                        titleBindingGeneration = -1L;
                    }
                    return stock;
                }
                currentTitleBinding = new WeakReference<Object>(binding);
                currentTitleItem = new WeakReference<Object>(item);
                titleBindingGeneration = state.generation;
                return TITLE_STATE.currentTitle(state.manager, state.queueId, state.catalogId, stock);
            }
        } catch (Throwable ignored) {
            return stock;
        }
    }

    public static CharSequence correctPlayerArtist(Object binding, Object item, CharSequence stock) {
        try {
            synchronized (TITLE_LOCK) {
                TitleCorrectionState.Snapshot state = TITLE_STATE.snapshot();
                if (!isCurrentTitle(state) || !titleItemMatches(state, item)) return stock;
                if (Boolean.TRUE.equals(invokeOptional(item, "isShowComposer"))
                        || intValue(invokeOptional(item, "getContentType"), 0) == 9) return stock;
                currentTitleBinding = new WeakReference<Object>(binding);
                currentTitleItem = new WeakReference<Object>(item);
                titleBindingGeneration = state.generation;
                return TITLE_STATE.currentArtist(state.manager, state.queueId, state.catalogId, stock);
            }
        } catch (Throwable ignored) {
            return stock;
        }
    }

    private static void beginTitleCorrection(Object manager, Object queueItem) {
        try {
            synchronized (TITLE_LOCK) {
                titleSourceQueue = queueItem;
                currentTitleBinding.clear();
                currentTitleItem.clear();
                titleBindingGeneration = -1L;
                titleRebindGeneration = -1L;
                Object item = invokeOptional(queueItem, "getItem");
                TITLE_STATE.setCacheNamespace(TITLE_PROFILE);
                TITLE_STATE.begin(manager, titleQueueId(queueItem), titleCatalogId(item),
                        stringValue(invokeOptional(item, "getPersistentId")),
                        stringValue(invokeOptional(item, "getTitle")));
                if (TITLE_DEBUG) {
                    TitleCorrectionState.Snapshot snapshot = TITLE_STATE.snapshot();
                    Log.w(TITLE_LOG_TAG, "begin q=" + snapshot.queueId
                            + " catalog=" + snapshot.catalogId
                            + " lang=" + snapshot.cacheNamespace);
                }
            }
        } catch (Throwable error) {
            Log.w(TITLE_LOG_TAG, "title identity unavailable", error);
        }
    }

    private static void resetTitleCorrection(Object manager) {
        synchronized (TITLE_LOCK) {
            if (!TITLE_STATE.reset(manager)) return;
            titleSourceQueue = null;
            currentTitleBinding.clear();
            currentTitleItem.clear();
            titleBindingGeneration = -1L;
            titleRebindGeneration = -1L;
        }
    }

    private static void enrichTitleCorrection(Object manager, Object queueItem) {
        try {
            synchronized (TITLE_LOCK) {
                TitleCorrectionState.Snapshot state = TITLE_STATE.snapshot();
                if (state.manager != manager || manager != currentManager || queueItem == null) return;
                // Only the identical current source object may complete an initially unknown queue.
                if (state.queueId.isEmpty() && queueItem == titleSourceQueue
                        && queueItem == currentQueueItem && !titleQueueId(queueItem).isEmpty()) {
                    beginTitleCorrection(manager, queueItem);
                    return;
                }
                Object item = invokeOptional(queueItem, "getItem");
                if (TITLE_STATE.enrich(manager, titleQueueId(queueItem), titleCatalogId(item),
                        stringValue(invokeOptional(item, "getPersistentId")),
                        stringValue(invokeOptional(item, "getTitle")))) {
                    titleSourceQueue = queueItem;
                }
            }
        } catch (Throwable error) {
            Log.w(TITLE_LOG_TAG, "title identity enrichment failed", error);
        }
    }

    private static String titleQueueId(Object queueItem) {
        return TitleCorrectionState.normalizeCatalogId(
                stringValue(invokeOptional(queueItem, "getPlaybackQueueId")));
    }

    private static String titleCatalogId(Object item) {
        if (item == null) return "";
        try {
            // 1. Direct subscription store ID (for Song / BasePlaybackItem / etc.)
            String storeId = TitleCorrectionState.normalizeCatalogId(
                    stringValue(invokeOptional(item, "getSubscriptionStoreId")));
            if (!storeId.isEmpty()) return storeId;

            // 2. PlayParams catalogId (from Attributes or MediaEntity)
            Object attrs = invokeOptional(item, "getAttributes");
            Object targetAttrs = (attrs != null) ? attrs : item;
            Object playParams = invokeOptional(targetAttrs, "getPlayParams");
            if (playParams == null) {
                playParams = getFieldValueQuietly(targetAttrs, "playParams");
            }
            if (playParams != null) {
                String catId = TitleCorrectionState.normalizeCatalogId(
                        stringValue(invokeOptional(playParams, "getCatalogId")));
                if (!catId.isEmpty()) return catId;
                catId = TitleCorrectionState.normalizeCatalogId(
                        stringValue(getFieldValueQuietly(playParams, "catalogId")));
                if (!catId.isEmpty()) return catId;
                catId = TitleCorrectionState.normalizeCatalogId(
                        stringValue(getFieldValueQuietly(playParams, "id")));
                if (!catId.isEmpty()) return catId;
            }

            // 3. MediaEntity.catalogId()
            String catId = TitleCorrectionState.normalizeCatalogId(
                    stringValue(invokeOptional(item, "catalogId")));
            if (!catId.isEmpty()) return catId;
        } catch (Throwable ignored) {}
        return "";
    }

    private static boolean isCurrentTitle(TitleCorrectionState.Snapshot state) {
        return TITLE_STATE.matchesSnapshot(state) && currentManager == state.manager
                && state.cacheNamespace.equals(TITLE_PROFILE)
                && state.queueId.equals(titleQueueId(titleSourceQueue))
                && state.catalogId.equals(titleCatalogId(invokeOptional(titleSourceQueue, "getItem")))
                && state.queueId.equals(titleQueueId(currentQueueItem));
    }

    private static boolean titleItemMatches(TitleCorrectionState.Snapshot state, Object item) {
        return item != null && state.queueId.equals(TitleCorrectionState.normalizeCatalogId(
                stringValue(invokeOptional(item, "getQueueId"))))
                && state.catalogId.equals(titleCatalogId(item));
    }

    private static void requestTitleCorrection() {
        final TitleCorrectionState.Snapshot state;
        synchronized (TITLE_LOCK) {
            TITLE_STATE.setCacheNamespace(TITLE_PROFILE);
            state = TITLE_STATE.snapshot();
            if (TITLE_DEBUG) {
                Log.d(TITLE_LOG_TAG, "request q=" + state.queueId
                        + " catalog=" + state.catalogId
                        + " lang=" + state.cacheNamespace);
            }
        }
        MAIN.post(new Runnable() {
            @Override public void run() {
                loadPersistedTitle(state);
            }
        });
    }

    private static void startTitleQuery(final TitleCorrectionState.Snapshot state, final int attempt) {
        synchronized (TITLE_LOCK) {
            if (!isCurrentTitle(state)) {
                if (TITLE_DEBUG) Log.d(TITLE_LOG_TAG, "skip stale title state");
                return;
            }
            TITLE_STATE.restoreCached(state);
            applyTitleCorrectionFromState(TITLE_STATE.snapshot());
            if (TITLE_STATE.snapshot().completed) {
                return;
            }
            final Object api = findCatalogApi();
            if (api == null) {
                Log.d(TITLE_LOG_TAG, "catalog api unavailable");
                if (attempt < 3) {
                    MAIN.postDelayed(new Runnable() {
                        @Override public void run() {
                            startTitleQuery(state, attempt + 1);
                        }
                    }, 300L);
                } else {
                    Log.w(TITLE_LOG_TAG, "host catalog unavailable; keep stock title");
                }
                return;
            }
            final TitleCorrectionState.Request request = TITLE_STATE.request();
            if (request == null) {
                if (TITLE_DEBUG) Log.d(TITLE_LOG_TAG, "no catalog request (cache or incomplete identity)");
                applyTitleCorrectionFromState(TITLE_STATE.snapshot());
                return;
            }
            if (TITLE_DEBUG) Log.w(TITLE_LOG_TAG, "catalog query cn/zh-CN id=" + request.catalogId);
            MAIN.postDelayed(new Runnable() {
                @Override public void run() {
                    synchronized (TITLE_LOCK) {
                        if (TITLE_STATE.fail(request) && TITLE_DEBUG) {
                            Log.w(TITLE_LOG_TAG, "catalog timeout id=" + request.catalogId);
                        }
                    }
                }
            }, TITLE_TIMEOUT_MS);
            CatalogTitleResolver.queryTrack(api, request.catalogId, TITLE_LANGUAGE, "F",
                    new CatalogTitleResolver.TrackCallback() {
                        @Override public void onTrack(final CatalogTitleResolver.TrackInfo track) {
                            MAIN.post(new Runnable() {
                                @Override public void run() {
                                    synchronized (TITLE_LOCK) {
                                        if (track != null) {
                                            completeTitleTrack(request, track);
                                        } else {
                                            fallbackRegionalTitle(request);
                                        }
                                    }
                                }
                            });
                        }
                        @Override public void onError(final Throwable error) {
                            MAIN.post(new Runnable() {
                                @Override public void run() {
                                    synchronized (TITLE_LOCK) {
                                        if (TITLE_STATE.fail(request)) {
                                            Log.w(TITLE_LOG_TAG, TITLE_DEBUG
                                                    ? "catalog failed id=" + request.catalogId
                                                    : "catalog query failed", error);
                                        }
                                    }
                                }
                            });
                        }
                    }, MAIN_EXECUTOR);
        }
    }

    /** cn already missed; only tw -> hk remain. The deadline stays with the original request. */
    private static void fallbackRegionalTitle(final TitleCorrectionState.Request request) {
        if (request == null) return;
        synchronized (TITLE_LOCK) {
            if (!TITLE_STATE.acceptsResult(request)) return;
        }
        final Object api = findCatalogApi();
        if (api == null) {
            completeTitleTrack(request, null);
            return;
        }
        // A late in-flight regional hit is cached and persisted, while completeTitleTrack keeps
        // the UI untouched once this request no longer applies.
        CatalogTitleResolver.regionalFallbackTracks(api, Collections.singletonList(request.catalogId),
                TITLE_LANGUAGE, "F", new CatalogTitleResolver.BatchTrackCallback() {
                    @Override public void onTracks(final Map<String, CatalogTitleResolver.TrackInfo> tracks) {
                        MAIN.post(new Runnable() {
                            @Override public void run() {
                                completeTitleTrack(request, tracks == null ? null
                                        : tracks.get(request.catalogId));
                            }
                        });
                    }
                    @Override public void onError(Throwable error) {
                        MAIN.post(new Runnable() {
                            @Override public void run() {
                                synchronized (TITLE_LOCK) {
                                    if (TITLE_STATE.fail(request) && TITLE_DEBUG) {
                                        Log.d(TITLE_LOG_TAG, "catalog fallback failed");
                                    }
                                }
                            }
                        });
                    }
                }, new Executor() {
                    // Responses arrive through the continuation, not this executor, so an
                    // in-flight regional hit is still cached after the deadline; only new
                    // stage dispatches (tw -> hk) stop once the request no longer applies.
                    @Override public void execute(final Runnable task) {
                        MAIN.post(new Runnable() {
                            @Override public void run() {
                                synchronized (TITLE_LOCK) {
                                    if (!TITLE_STATE.acceptsResult(request)) return;
                                }
                                task.run();
                            }
                        });
                    }
                });
    }

    /** Resolver results are already simplified at extraction. */
    private static void completeTitleTrack(TitleCorrectionState.Request request,
                                          CatalogTitleResolver.TrackInfo result) {
        if (request == null) return;
        synchronized (TITLE_LOCK) {
            String title;
            String artist;
            if (result != null) {
                title = result.title;
                artist = result.artist;
            } else {
                TitleCorrectionState.TrackInfo known = TITLE_STATE.getCachedTrack(request.catalogId);
                title = known == null ? null : known.title;
                artist = known == null ? null : known.artist;
            }
            boolean accepted = TITLE_STATE.acceptsResult(request);
            if (TITLE_STATE.completeTrack(request, title, artist)) {
                if (TITLE_DEBUG) {
                    Log.w(TITLE_LOG_TAG, "catalog track ready id=" + request.catalogId
                            + " title=" + title + " artist=" + artist);
                }
                applyTitleCorrectionFromState(TITLE_STATE.snapshot());
            }
            boolean hasText = title != null && !title.isEmpty() || artist != null && !artist.isEmpty();
            if (accepted && hasText) {
                persistTrack(request.catalogId, new TitleCorrectionState.TrackInfo(title, artist));
                triggerActiveControllersRefresh();
            } else if (!accepted && result != null && hasText) {
                // Timed out, superseded or reset: keep the catalog answer for the next bind
                // without rebinding, refreshing the notification or rebuilding lists now.
                TitleCorrectionState.TrackInfo late = new TitleCorrectionState.TrackInfo(title, artist);
                TITLE_STATE.putCachedTrack(request.catalogId, late);
                persistTrack(request.catalogId, late);
            }
        }
    }

    private static File titleCacheDirectory() {
        try {
            Object directory = invokeOptional(appleApplication(), "getFilesDir");
            return directory instanceof File ? (File) directory : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** All disk access is serialized off main; identity is rechecked after loading. */
    private static void loadPersistedTitle(final TitleCorrectionState.Snapshot state) {
        synchronized (TITLE_LOCK) {
            if (!isCurrentTitle(state)) return;
            if (state.completed || state.pending || state.catalogId.isEmpty()) {
                startTitleQuery(state, 0);
                return;
            }
        }
        final File directory = titleCacheDirectory();
        if (directory == null) {
            startTitleQuery(state, 0);
            return;
        }
        TITLE_IO.execute(new Runnable() {
            @Override public void run() {
                TitleCorrectionState.TrackInfo info = null;
                try {
                    if (titleCacheStore == null) titleCacheStore = new TitleCacheStore(directory);
                    info = titleCacheStore.getTrack(state.catalogId);
                } catch (Throwable error) {
                    Log.w(TITLE_LOG_TAG, "title cache read failed", error);
                }
                final TitleCorrectionState.TrackInfo trackInfo = info;
                MAIN.post(new Runnable() {
                    @Override public void run() {
                        synchronized (TITLE_LOCK) {
                            if (!isCurrentTitle(state)) return;
                            if (trackInfo != null) {
                                TITLE_STATE.restoreTrack(state, trackInfo);
                                applyTitleCorrectionFromState(TITLE_STATE.snapshot());
                            }
                            startTitleQuery(state, 0);
                        }
                    }
                });
            }
        });
    }

    private static void persistTrack(final String catalogId,
                                     final TitleCorrectionState.TrackInfo track) {
        persistTracks(Collections.singletonMap(catalogId, track));
    }

    /** Coalesces bursts into one queued TITLE_IO putAllTracks (one file rewrite). */
    private static void persistTracks(Map<String, TitleCorrectionState.TrackInfo> tracks) {
        if (tracks == null || tracks.isEmpty()) return;
        final File directory = titleCacheDirectory();
        if (directory == null) return;
        synchronized (PENDING_TRACK_WRITES) {
            PENDING_TRACK_WRITES.putAll(tracks);
            if (trackWriteScheduled) return;
            trackWriteScheduled = true;
        }
        TITLE_IO.execute(new Runnable() {
            @Override public void run() {
                flushTrackWrites(directory);
            }
        });
    }

    private static void flushTrackWrites(File directory) {
        Map<String, TitleCorrectionState.TrackInfo> batch;
        synchronized (PENDING_TRACK_WRITES) {
            trackWriteScheduled = false;
            if (PENDING_TRACK_WRITES.isEmpty()) return;
            batch = new LinkedHashMap<String, TitleCorrectionState.TrackInfo>(PENDING_TRACK_WRITES);
            PENDING_TRACK_WRITES.clear();
        }
        try {
            if (titleCacheStore == null) titleCacheStore = new TitleCacheStore(directory);
            if (!titleCacheStore.putAllTracks(batch)) {
                Log.w(TITLE_LOG_TAG, "title cache write failed");
            }
        } catch (Throwable error) {
            Log.w(TITLE_LOG_TAG, "title cache write failed", error);
        }
    }

    /**
     * r53: hand the car a card-sized https cover URL instead of the full-size original.
     *
     * The launcher card and the Atomic widget fetch this URL in their own process, so a
     * 1000x1000 artwork (~200-400 kB) is what "big image times out and the old picture
     * stays on screen" looks like; the open-source 7tattoo/vivo-car-atomic-lyrics skill
     * pins 480 px for the same reason and requires http(s) only. Apple Music puts the
     * size into the last path segment ("1000x1000bb.jpg"), so rewrite just that segment
     * and return every other shape untouched.
     */
    public static Uri coverUri(Uri uri) {
        if (uri == null) return null;
        String text = uri.toString();
        int slash = text.lastIndexOf('/');
        if (slash <= 0 || slash + 1 >= text.length()) return uri;
        String last = text.substring(slash + 1);
        if (!last.matches("\\d+x\\d+(?:bb|sr|sc|w)?\\.(?:jpg|jpeg|png|webp)")) return uri;
        if (last.startsWith("480x480")) return uri;
        return Uri.parse(text.substring(0, slash + 1) + "480x480bb.jpg");
    }

    /** Cached values are simplified when stored (resolver and disk load); one lookup per call. */
    public static String resolveItemTitle(Object item, String stockTitle) {
        if (item == null) return stockTitle;
        try {
            String catalogId = titleCatalogId(item);
            if (catalogId.isEmpty()) return stockTitle;
            TitleCorrectionState.TrackInfo track = TITLE_STATE.getCachedTrack(catalogId);
            if (track == null || !track.artistResolved) prefetchSong(item, catalogId);
            if (track != null && !track.title.isEmpty()) return track.title;
            return stockTitle;
        } catch (Throwable ignored) {
            return stockTitle;
        }
    }

    public static String resolveItemArtist(Object item, String stockArtist) {
        if (item == null) return stockArtist;
        try {
            String catalogId = titleCatalogId(item);
            if (!catalogId.isEmpty()) {
                TitleCorrectionState.TrackInfo track = TITLE_STATE.getCachedTrack(catalogId);
                if (track == null || !track.artistResolved) prefetchSong(item, catalogId);
                if (track != null && !track.artist.isEmpty()) return track.artist;
            }
            return ChineseConverter.toSimplified(stockArtist);
        } catch (Throwable ignored) {
            return stockArtist;
        }
    }

    public static void enqueuePrefetch(String catalogId) {
        catalogId = TitleCorrectionState.normalizeCatalogId(catalogId);
        if (catalogId.isEmpty()) return;
        TitleCorrectionState.TrackInfo cached = TITLE_STATE.getCachedTrack(catalogId);
        if (cached != null && cached.artistResolved) return;
        schedulePrefetch(catalogId);
    }

    /** Getter paths already did the cache lookup; only songs go to the /songs endpoint. */
    private static void prefetchSong(Object item, String catalogId) {
        if (isSongItem(item)) schedulePrefetch(catalogId);
    }

    private static void schedulePrefetch(String catalogId) {
        synchronized (PREFETCH_LOCK) {
            if (PREFETCH_SEEN.contains(catalogId)) return;
            if (PREFETCH_PENDING.size() >= 1000) return;
            Long missedAt = CATALOG_MISSES.get(catalogId);
            if (missedAt != null) {
                if (android.os.SystemClock.uptimeMillis() - missedAt.longValue() < CATALOG_MISS_TTL_MS) {
                    return;
                }
                CATALOG_MISSES.remove(catalogId);
            }
            PREFETCH_SEEN.add(catalogId);
            PREFETCH_PENDING.add(catalogId);
            if (!prefetchScheduled) {
                prefetchScheduled = true;
                MAIN.postDelayed(new Runnable() {
                    @Override public void run() {
                        drainPrefetchQueue();
                    }
                }, 150L);
            }
        }
    }

    private static void recordCatalogMisses(List<String> catalogIds, Map<String, ?> found) {
        long now = android.os.SystemClock.uptimeMillis();
        synchronized (PREFETCH_LOCK) {
            for (String id : catalogIds) {
                if (!found.containsKey(id)) CATALOG_MISSES.put(id, Long.valueOf(now));
            }
        }
    }

    /**
     * Albums, playlists, artists, stations and videos share the getters but their IDs are not
     * song IDs. Model items expose a content type (1 song, 36 classical piece); mediaapi
     * entities and Attributes expose a kind. Unknown shapes keep the pre-filter behavior.
     */
    private static boolean isSongItem(Object item) {
        int probes = songProbes(item.getClass());
        if ((probes & SONG_PROBE_CONTENT_TYPE) != 0) {
            int type = intValue(invokeOptional(item, "getContentType"), 0);
            if (type > 0) return type == 1 || type == 36;
        }
        if ((probes & SONG_PROBE_KIND) != 0) {
            Boolean song = songKind(invokeOptional(item, "getKind"));
            if (song != null) return song.booleanValue();
        }
        Boolean song = playParamsSongKind(item, probes);
        if (song != null) return song.booleanValue();
        if ((probes & SONG_PROBE_ATTRIBUTES) != 0) {
            Object attributes = invokeOptional(item, "getAttributes");
            if (attributes != null && attributes != item) {
                song = playParamsSongKind(attributes, songProbes(attributes.getClass()));
                if (song != null) return song.booleanValue();
            }
        }
        return true;
    }

    private static Boolean playParamsSongKind(Object target, int probes) {
        if ((probes & SONG_PROBE_PLAY_PARAMS) == 0) return null;
        Object playParams = invokeOptional(target, "getPlayParams");
        if (playParams == null) playParams = getFieldValueQuietly(target, "playParams");
        return playParams == null ? null : songKind(invokeOptional(playParams, "getKind"));
    }

    private static int songProbes(Class<?> type) {
        Integer cached = SONG_PROBES.get(type);
        if (cached != null) return cached.intValue();
        int probes = 0;
        if (hasMethod(type, "getContentType")) probes |= SONG_PROBE_CONTENT_TYPE;
        if (hasMethod(type, "getKind")) probes |= SONG_PROBE_KIND;
        if (hasMethod(type, "getPlayParams") || lookupField(type, "playParams") != null) {
            probes |= SONG_PROBE_PLAY_PARAMS;
        }
        if (hasMethod(type, "getAttributes")) probes |= SONG_PROBE_ATTRIBUTES;
        SONG_PROBES.put(type, Integer.valueOf(probes));
        return probes;
    }

    private static Boolean songKind(Object kind) {
        if (kind instanceof Number) {
            int type = ((Number) kind).intValue();
            return type > 0 ? Boolean.valueOf(type == 1 || type == 36) : null;
        }
        String value = kind == null ? "" : String.valueOf(kind).trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) return null;
        return Boolean.valueOf(value.equals("song") || value.equals("songs")
                || value.equals("librarysong") || value.endsWith("-songs"));
    }

    private static void releasePrefetch(List<String> catalogIds) {
        synchronized (PREFETCH_LOCK) {
            PREFETCH_SEEN.removeAll(catalogIds);
        }
    }

    public static void registerActiveController(Object controller) {
        if (controller == null) return;
        synchronized (ACTIVE_CONTROLLERS) {
            Iterator<WeakReference<Object>> it = ACTIVE_CONTROLLERS.iterator();
            while (it.hasNext()) {
                Object c = it.next().get();
                if (c == null) {
                    it.remove();
                } else if (c == controller) {
                    return;
                }
            }
            ACTIVE_CONTROLLERS.add(new WeakReference<Object>(controller));
        }
    }

    public static void onPlaylistTrack(Object controller, Object entity) {
        if (controller != null) {
            registerActiveController(controller);
        }
        if (entity != null) {
            String id = titleCatalogId(entity);
            Object attrs = invokeOptional(entity, "getAttributes");
            if (!id.isEmpty()) {
                TitleCorrectionState.TrackInfo track = TITLE_STATE.getCachedTrack(id);
                if (attrs != null) {
                    if (track != null && !track.title.isEmpty()) {
                        invokeOptional(attrs, "setName", track.title);
                    }
                    String artist = track != null && !track.artist.isEmpty() ? track.artist
                            : ChineseConverter.toSimplified(
                                    stringValue(invokeOptional(attrs, "getArtistName")));
                    if (!artist.isEmpty()) {
                        invokeOptional(attrs, "setArtistName", artist);
                    }
                }
                if (track == null || !track.artistResolved) prefetchSong(entity, id);
            } else if (attrs != null) {
                String stockArtist = stringValue(invokeOptional(attrs, "getArtistName"));
                if (stockArtist != null && !stockArtist.isEmpty()) {
                    invokeOptional(attrs, "setArtistName", ChineseConverter.toSimplified(stockArtist));
                }
            }
        }
    }

    public static void triggerActiveControllersRefresh() {
        MAIN.post(new Runnable() {
            @Override public void run() {
                final long seq = REFRESH_SEQUENCE.incrementAndGet();
                MAIN.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (seq != REFRESH_SEQUENCE.get()) {
                            return;
                        }
                        List<Object> targets = new ArrayList<Object>();
                        synchronized (ACTIVE_CONTROLLERS) {
                            Iterator<WeakReference<Object>> it = ACTIVE_CONTROLLERS.iterator();
                            while (it.hasNext()) {
                                Object c = it.next().get();
                                if (c == null) {
                                    it.remove();
                                } else {
                                    targets.add(c);
                                }
                            }
                        }
                        for (Object ctrl : targets) {
                            invokeOptional(ctrl, "requestModelBuild");
                        }
                    }
                }, 300L);
            }
        });
    }

    private static void drainPrefetchQueue() {
        final List<String> batch = new ArrayList<String>();
        synchronized (PREFETCH_LOCK) {
            prefetchScheduled = false;
            Iterator<String> it = PREFETCH_PENDING.iterator();
            while (it.hasNext() && batch.size() < 100) {
                batch.add(it.next());
                it.remove();
            }
            if (!PREFETCH_PENDING.isEmpty()) {
                prefetchScheduled = true;
                MAIN.postDelayed(new Runnable() {
                    @Override public void run() {
                        drainPrefetchQueue();
                    }
                }, 300L);
            }
        }
        if (batch.isEmpty()) return;

        final TitleCorrectionState.CacheRequest diskRequest = TITLE_STATE.beginCacheRestore(batch);
        final File directory = titleCacheDirectory();
        if (directory != null) {
            TITLE_IO.execute(new Runnable() {
                @Override public void run() {
                    try {
                        if (titleCacheStore == null) titleCacheStore = new TitleCacheStore(directory);
                        final Map<String, TitleCorrectionState.TrackInfo> diskHits =
                                titleCacheStore.getAllTracks(batch);
                        if (!diskHits.isEmpty()) {
                            MAIN.post(new Runnable() {
                                @Override public void run() {
                                    Map<String, TitleCorrectionState.TrackInfo> accepted =
                                            TITLE_STATE.putCachedTracks(diskRequest, diskHits);
                                    if (!accepted.isEmpty()) {
                                        refreshCurrentCachedTrack();
                                        triggerActiveControllersRefresh();
                                    }
                                }
                            });
                        }
                        final List<String> missing = new ArrayList<String>();
                        for (String id : batch) {
                            TitleCorrectionState.TrackInfo hit = diskHits.get(id);
                            if (hit == null || !hit.artistResolved) missing.add(id);
                        }
                        List<String> completeHits = new ArrayList<String>(batch);
                        completeHits.removeAll(missing);
                        releasePrefetch(completeHits);
                        if (!missing.isEmpty()) {
                            MAIN.post(new Runnable() {
                                @Override public void run() {
                                    queryCatalogBatch(missing);
                                }
                            });
                        }
                    } catch (Throwable error) {
                        MAIN.post(new Runnable() {
                            @Override public void run() {
                                queryCatalogBatch(batch);
                            }
                        });
                    }
                }
            });
        } else {
            queryCatalogBatch(batch);
        }
    }

    private static void queryCatalogBatch(final List<String> catalogIds) {
        final Object api = findCatalogApi();
        if (api == null || catalogIds.isEmpty()) {
            releasePrefetch(catalogIds);
            return;
        }
        final TitleCorrectionState.CacheRequest cacheRequest = TITLE_STATE.beginCacheRequest(catalogIds);
        final AtomicBoolean settled = new AtomicBoolean();
        MAIN.postDelayed(new Runnable() {
            @Override public void run() {
                if (settled.compareAndSet(false, true)) {
                    releasePrefetch(catalogIds);
                    if (TITLE_DEBUG) Log.d(TITLE_LOG_TAG, "batch query timeout; allow later retry");
                }
            }
        }, TITLE_TIMEOUT_MS);
        CatalogTitleResolver.batchQueryTracks(api, catalogIds, TITLE_LANGUAGE, "F",
                new CatalogTitleResolver.BatchTrackCallback() {
                    @Override public void onTracks(Map<String, CatalogTitleResolver.TrackInfo> rawTracks) {
                        onTracks(rawTracks, false);
                    }
                    /** complete: every cn/tw/hk stage answered, so absent IDs are real misses. */
                    @Override public void onTracks(final Map<String, CatalogTitleResolver.TrackInfo> rawTracks,
                                                   final boolean complete) {
                        if (settled.get()) return;
                        final Map<String, TitleCorrectionState.TrackInfo> tracks =
                                new LinkedHashMap<String, TitleCorrectionState.TrackInfo>();
                        if (rawTracks != null) {
                            for (Map.Entry<String, CatalogTitleResolver.TrackInfo> entry : rawTracks.entrySet()) {
                                if (entry.getValue() != null) {
                                    tracks.put(entry.getKey(), new TitleCorrectionState.TrackInfo(
                                            entry.getValue().title, entry.getValue().artist));
                                }
                            }
                        }
                        MAIN.post(new Runnable() {
                            @Override public void run() {
                                if (!settled.compareAndSet(false, true)) return;
                                if (complete) recordCatalogMisses(catalogIds, tracks);
                                Map<String, TitleCorrectionState.TrackInfo> accepted =
                                        TITLE_STATE.putCachedTracks(cacheRequest, tracks);
                                releasePrefetch(catalogIds);
                                persistBatchTracks(accepted);
                                if (!accepted.isEmpty()) {
                                    refreshCurrentCachedTrack();
                                    triggerActiveControllersRefresh();
                                }
                            }
                        });
                    }
                    @Override public void onError(Throwable error) {
                        if (!settled.compareAndSet(false, true)) return;
                        releasePrefetch(catalogIds);
                        Log.w(TITLE_LOG_TAG, "batch query failed for " + catalogIds.size() + " items", error);
                    }
                }, MAIN_EXECUTOR);
    }

    private static void refreshCurrentCachedTrack() {
        synchronized (TITLE_LOCK) {
            TitleCorrectionState.Snapshot state = TITLE_STATE.snapshot();
            if (isCurrentTitle(state) && TITLE_STATE.refreshCachedTrack(state)) {
                applyTitleCorrectionFromState(TITLE_STATE.snapshot());
            }
        }
    }

    private static void persistBatchTracks(final Map<String, TitleCorrectionState.TrackInfo> tracks) {
        persistTracks(tracks);
    }

    private static Object findCatalogApi() {
        try {
            Class<?> holder = Class.forName(
                    "com.apple.android.music.mediaapi.repository.MediaApiRepositoryHolder");
            Object companion = findField(holder, "Companion").get(null);
            Object api = invokeOptional(companion, "getMediaApi");
            if (api == null) return null;
            CatalogQueryMethod.resolve(api.getClass(), "F");
            return api;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void applyTitleCorrectionFromState(TitleCorrectionState.Snapshot state) {
        if (!isCurrentTitle(state) || state.correctedTitle == null && state.correctedArtist == null) return;
        writeCorrectedTrack(invokeOptional(titleSourceQueue, "getItem"),
                state.correctedTitle, state.correctedArtist);
        try {
            if (applyTitleCorrection(currentMediaItem(state.manager))) {
                refreshTitleNotification(state);
            }
        } catch (Throwable ignored) {
        }
        Object binding = currentTitleBinding.get();
        Object item = currentTitleItem.get();
        String title = state.correctedTitle == null ? "" : state.correctedTitle;
        String artist = state.correctedArtist == null ? "" : state.correctedArtist;
        if (binding != null && titleBindingGeneration == state.generation
                && titleItemMatches(state, item)
                && (titleRebindGeneration != state.generation || reboundTitleItem.get() != item
                    || reboundTitleBinding.get() != binding
                    || !reboundTitle.equals(title) || !reboundArtist.equals(artist))) {
            titleRebindGeneration = state.generation;
            reboundTitle = title;
            reboundArtist = artist;
            reboundTitleItem = new WeakReference<Object>(item);
            reboundTitleBinding = new WeakReference<Object>(binding);
            // 1614 q8.ma: q0(PlaybackItem) sets the now-playing item, r0 is the binding's
            // own PlaybackItem reference. Only rebind through a PlaybackItem-accepting setter.
            if (invokeOptional(binding, "q0", item) == null) {
                invokeOptional(binding, "setItem", item);
            }
        }
        if (TITLE_DEBUG) {
            Log.d(TITLE_LOG_TAG, "catalog title ready id=" + state.catalogId
                    + " generation=" + state.generation);
        }
    }

    private static boolean applyTitleCorrection(Object mediaItem) {
        try {
            synchronized (TITLE_LOCK) {
                TitleCorrectionState.Snapshot state = TITLE_STATE.snapshot();
                if (mediaItem == null || !isCurrentTitle(state)
                        || state.correctedTitle == null && state.correctedArtist == null) return false;
                Object metadata = getFieldValue(mediaItem, "d");
                Bundle extras = getMetadataExtras(metadata);
                if (extras == null || !state.queueId.equals(TitleCorrectionState.normalizeCatalogId(
                        String.valueOf(extras.getLong(APPLE_QUEUE_ID, -1L))))
                        || !state.catalogId.equals(TitleCorrectionState.normalizeCatalogId(
                        extras.getString(APPLE_MEDIA_ID)))) return false;
                boolean changed = writeCorrectedTrack(metadata, state.correctedTitle, state.correctedArtist);
                writeCorrectedTrack(invokeOptional(titleSourceQueue, "getItem"),
                        state.correctedTitle, state.correctedArtist);
                return changed;
            }
        } catch (Throwable error) {
            Log.w(TITLE_LOG_TAG, "native title update skipped", error);
        }
        return false;
    }

    /** Rebuilds only the stock notification, never the player item, metadata or PlaybackState. */
    private static void refreshTitleNotification(TitleCorrectionState.Snapshot state) {
        try {
            if (!isCurrentTitle(state)) return;
            Object session = getFieldValue(getFieldValue(state.manager, "a"), "b");
            Object service = getFieldValue(getFieldValue(session, "a"), "f");
            if (service == null || !"com.apple.android.music.player.MediaPlaybackService"
                    .equals(service.getClass().getName()) || getFieldValue(service, "y") != session
                    || invokeOptional(session, "c") != state.manager) return;
            Method refresh = findCompatibleMethod(service.getClass(), "g",
                    new Object[]{session, Boolean.FALSE}, false);
            Class<?>[] parameters = refresh.getParameterTypes();
            if (!"J4.d3".equals(refresh.getDeclaringClass().getName())
                    || !"J4.m2".equals(parameters[0].getName())
                    || parameters[1] != Boolean.TYPE || Modifier.isStatic(refresh.getModifiers())) return;
            refresh.invoke(service, session, Boolean.FALSE);
        } catch (Throwable error) {
            Log.w(TITLE_LOG_TAG, "notification refresh unavailable; keep stock notification", error);
        }
    }

    /** The only reflective writes: verified 1611 title/artist fields on these exact classes. */
    private static boolean writeCorrectedTrack(Object target, String title, String artist) {
        if (target == null) return false;
        try {
            String type = target.getClass().getName();
            Class<?> expected;
            String[][] specs;
            if ("z3.y".equals(type)) {
                expected = CharSequence.class;
                specs = new String[][]{{"a", title}, {"b", artist}};
            } else if ("com.apple.android.music.playback.model.StoreMediaItem".equals(type)) {
                expected = String.class;
                specs = new String[][]{{"title", title}, {"artistName", artist}};
            } else {
                return false;
            }
            boolean changed = false;
            for (String[] spec : specs) {
                String val = spec[1];
                if (val == null || val.isEmpty()) continue;
                Field field = findField(target.getClass(), spec[0]);
                if (Modifier.isStatic(field.getModifiers()) || field.getType() != expected) continue;
                if (!val.equals(field.get(target))) {
                    field.set(target, val);
                    changed = true;
                }
            }
            return changed;
        } catch (Throwable error) {
            Log.w(TITLE_LOG_TAG, "title field unavailable; keep stock title", error);
        }
        return false;
    }

    /** Called from the media-session seek path so a drag jumps to the requested lyric immediately. */
    public static void onSeek(Object playbackManager, long position) {
        try {
            long generation = GENERATION.get();
            LyricsState state = lyricsState;
            if (!isCurrent(playbackManager, generation) || state.times.length == 0 || state.texts.length == 0) {
                return;
            }
            requestLinePublish(playbackManager,
                    lineForPosition(position, state.times, state.texts), generation, true);
            MAIN.postDelayed(new SeekRefreshTask(playbackManager, generation), 120L);
        } catch (Throwable ignored) {
        }
    }

    /** Fallback for callers that do not have the target position available. */
    public static void onSeek(Object playbackManager) {
        onSeek(playbackManager, controllerPosition(playbackManager));
    }

    /**
     * Replays the whole-LRC state whenever any MediaController registers (Atomic Player at the
     * widget, 车联 when the phone reconnects to the head unit).
     *
     * <p>r60: this used to answer Atomic Player only. The head unit's 车联 client attaches a
     * controller on every car connection, and the same controller can arrive mid-track, after the
     * per-track publish burst is over - by then the helper has nothing left to send and 车联 waits
     * for the heartbeat. Replaying here makes a re-attach deterministic instead of a coin flip.
     */
    public static void onAtomicControllerConnected(String packageName) {
        try {
            boolean atomic = ATOMIC_CONTROLLER_PACKAGE.equals(packageName);
            if (LYRIC_DEBUG) {
                Log.i(LYRIC_LOG_TAG, "controller connected pkg=" + packageName + " " + BUILD_MARKER);
            }
            if (DIAGNOSTIC_MODE && atomic) {
                long since = trackStartUptime > 0L
                        ? android.os.SystemClock.uptimeMillis() - trackStartUptime : -1L;
                atomicConnectDiag = "conn=y@" + since;
                // Probe exactly what Atomic sees at connection time. The session's compat layer
                // may not be wired up at first-lyric time (I3.l.c is live but c.D.a and c.E
                // are null), so we retry here with up to 3 x 300ms delays, then bust the cache
                // so the next lyric update surfaces the fresh result.
                Object mgr;
                synchronized (STATE_LOCK) {
                    mgr = currentManager;
                }
                if (mgr != null) {
                    final Object capturedMgr = mgr;
                    Runnable retry = new Runnable() {
                        int attempts = 0;
                        @Override public void run() {
                            String result = probeSessionAsAtomicSees(capturedMgr);
                            boolean succeeded = !result.contains("sing=null")
                                    && !result.contains("A=null")
                                    && !result.contains("A=sing=ok")
                                    && !result.startsWith("D1 A=sing=ok B=null");
                            synchronized (STATE_LOCK) {
                                sessionProbeDiag = result;
                                // Always bust the cache so the next lyric update re-reads this
                                sessionProbeGeneration = -1L;
                            }
                            if (!succeeded && ++attempts < 3) {
                                MAIN.postDelayed(this, 300L);
                            }
                        }
                    };
                    MAIN.postDelayed(retry, 100L);
                }
            }

            Object manager;
            long generation;
            String whole;
            int status;
            long stateSequence;
            synchronized (STATE_LOCK) {
                manager = currentManager;
                generation = GENERATION.get();
                whole = atomicWhole;
                status = atomicStatus;
                stateSequence = ATOMIC_STATE_SEQUENCE.get();
            }
            if (!isCurrent(manager, generation) || status == Integer.MIN_VALUE) {
                return;
            }

            scheduleMetadataReapply(manager, generation);
            for (long delay : ATOMIC_CONNECT_REPLAY_DELAYS_MS) {
                MAIN.postDelayed(new AtomicReplayTask(manager, generation, whole,
                        status, stateSequence, false), delay);
            }
        } catch (Throwable ignored) {
        }
    }

    private static final class SeekRefreshTask implements Runnable {
        private final Object manager;
        private final long generation;

        SeekRefreshTask(Object manager, long generation) {
            this.manager = manager;
            this.generation = generation;
        }

        @Override
        public void run() {
            LyricsState state = lyricsState;
            if (!isCurrent(manager, generation) || state.times.length == 0 || state.texts.length == 0) {
                return;
            }
            requestLinePublish(manager,
                    lineForPosition(controllerPosition(manager), state.times, state.texts), generation);
        }
    }

    private static final class MetadataReapplyTask implements Runnable {
        private final Object manager;
        private final long generation;

        MetadataReapplyTask(Object manager, long generation) {
            this.manager = manager;
            this.generation = generation;
        }

        @Override
        public void run() {
            if (!isCurrent(manager, generation) || metadataHasAtomicSupport(manager, generation)) {
                return;
            }

            String line;
            String whole;
            int status;
            synchronized (STATE_LOCK) {
                line = lastLine;
                whole = lastWhole;
                status = lastStatus;
            }
            if (status != Integer.MIN_VALUE) {
                requestPublish(manager, line == null ? "" : line, whole == null ? "" : whole,
                        status, generation, true);
            }
        }
    }

    private static void scheduleMetadataReapply(Object manager, long generation) {
        for (long delay : METADATA_REAPPLY_DELAYS_MS) {
            MAIN.postDelayed(new MetadataReapplyTask(manager, generation), delay);
        }
    }

    private static void scheduleLoad(Object manager, long generation, long expectedQueueId, long delay) {
        synchronized (STATE_LOCK) {
            if (!isCurrent(manager, generation)) {
                return;
            }
            if (activeLoadGeneration == generation && activeLoadManager == manager) {
                return;
            }
            activeLoadGeneration = generation;
            activeLoadManager = manager;
        }
        MAIN.postDelayed(new LoadTask(manager, generation, expectedQueueId, 0), delay);
    }

    private static boolean shouldReloadLyrics() {
        synchronized (STATE_LOCK) {
            long generation = GENERATION.get();
            boolean active = activeLoadGeneration == generation && activeLoadManager == currentManager;
            return !active && lyricsState.texts.length == 0 && lastStatus != STATUS_LOADING;
        }
    }

    private static void finishLoad(Object manager, long generation) {
        synchronized (STATE_LOCK) {
            if (activeLoadGeneration == generation && activeLoadManager == manager) {
                activeLoadGeneration = -1L;
                activeLoadManager = null;
            }
        }
    }

    private static void retryLoadAfterFailure(Object manager, long generation) {
        long expectedQueueId;
        long delay;
        synchronized (STATE_LOCK) {
            if (!isCurrent(manager, generation) || lyricsState.texts.length != 0 || loadRetryCount >= 2) {
                return;
            }
            loadRetryCount++;
            expectedQueueId = currentExpectedQueueId;
            delay = LOAD_RETRY_MS * (4L * loadRetryCount);
        }
        scheduleLoad(manager, generation, expectedQueueId, delay);
    }

    private static final class LoadTask implements Runnable {
        private final Object manager;
        private final long generation;
        private final long expectedQueueId;
        private final int attempt;

        LoadTask(Object manager, long generation, long expectedQueueId, int attempt) {
            this.manager = manager;
            this.generation = generation;
            this.expectedQueueId = expectedQueueId;
            this.attempt = attempt;
        }

        @Override
        public void run() {
            if (!isCurrent(manager, generation)) {
                return;
            }

            try {
                Object playbackItem = currentPlaybackItem(manager);
                long queueId = longValue(invokeOptional(playbackItem, "getQueueId"), 0L);
                long requiredQueueId = currentExpectedQueueId > 0L ? currentExpectedQueueId : expectedQueueId;
                if (playbackItem == null || (requiredQueueId > 0L && queueId > 0L && requiredQueueId != queueId)) {
                    if (attempt + 1 < MAX_LOAD_ATTEMPTS) {
                        MAIN.postDelayed(new LoadTask(manager, generation, requiredQueueId, attempt + 1), LOAD_RETRY_MS);
                        return;
                    }
                    if (playbackItem == null) {
                        retryOrFinish(STATUS_FAILED);
                        return;
                    }
                }

                synchronized (STATE_LOCK) {
                    if (!isCurrent(manager, generation)) {
                        return;
                    }
                    currentPlaybackItem = playbackItem;
                    currentPlaybackItemGeneration = generation;
                }
                requestPublish(manager, "", "", STATUS_LOADING, generation);

                boolean hasLyrics = booleanValue(invokeOptional(playbackItem, "hasLyrics"));
                boolean hasCustomLyrics = booleanValue(invokeOptional(playbackItem, "hasCustomLyrics"));
                if (hasCustomLyrics) {
                    String custom = stringValue(invokeOptional(playbackItem, "getCustomLyrics"));
                    if (!custom.trim().isEmpty()) {
                        consumeRawLyrics(manager, generation, custom, controllerDuration(manager));
                        finishLoad(manager, generation);
                        return;
                    }
                }

                if (!hasLyrics && !hasCustomLyrics) {
                    retryOrFinish(STATUS_NO_LYRICS);
                    return;
                }

                loadWithAppleViewModel(manager, generation, playbackItem);
            } catch (Throwable error) {
                if (LYRIC_DEBUG && attempt == 0) {
                    Log.w(LYRIC_LOG_TAG, "lyrics load failed: " + error.getClass().getName(), error);
                }
                retryOrFinish(STATUS_FAILED);
            }
        }

        private void retryOrFinish(int finalStatus) {
            if (!isCurrent(manager, generation)) {
                return;
            }
            if (attempt + 1 < MAX_LOAD_ATTEMPTS) {
                long requiredQueueId = currentExpectedQueueId > 0L ? currentExpectedQueueId : expectedQueueId;
                MAIN.postDelayed(new LoadTask(manager, generation, requiredQueueId, attempt + 1), LOAD_RETRY_MS);
            } else {
                finishLoad(manager, generation);
                requestPublish(manager, "", "-1", finalStatus, generation);
                if (finalStatus == STATUS_FAILED || finalStatus == STATUS_NO_LYRICS) {
                    retryLoadAfterFailure(manager, generation);
                }
            }
        }
    }

    private static void loadWithAppleViewModel(Object manager, long generation, Object playbackItem) throws Exception {
        Application application = appleApplication();
        Class<?> viewModelClass = Class.forName("com.apple.android.music.player.viewmodel.PlayerLyricsViewModel");
        Constructor<?> constructor = viewModelClass.getConstructor(Application.class);
        Object viewModel = constructor.newInstance(application);
        Object liveData = invokeRequired(viewModel, "getLyricsResult");
        Method observeForever = null;
        for (Method method : liveData.getClass().getMethods()) {
            if (!"observeForever".equals(method.getName()) || method.getParameterTypes().length != 1) {
                continue;
            }
            Class<?> parameterType = method.getParameterTypes()[0];
            if (observeForever == null || parameterType.isInterface()) {
                observeForever = method;
            }
        }
        if (observeForever == null) {
            throw new NoSuchMethodException(liveData.getClass().getName() + ".observeForever(Observer)");
        }
        Class<?> observerType = observeForever.getParameterTypes()[0];
        final LyricsObserver handler = new LyricsObserver(manager, generation, playbackItem, liveData, observerType);
        Object observer = Proxy.newProxyInstance(observerType.getClassLoader(), new Class<?>[]{observerType}, handler);
        handler.observer = observer;
        observeForever.invoke(liveData, observer);
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                handler.onTimeout();
            }
        }, LYRICS_RESULT_TIMEOUT_MS);
        try {
            invokeRequired(viewModel, "loadLyrics", playbackItem);
        } catch (Exception error) {
            handler.cancel();
            throw error;
        }
    }

    private static final class LyricsObserver implements InvocationHandler {
        private final Object manager;
        private final long generation;
        private final Object playbackItem;
        private final Object liveData;
        private final Class<?> observerType;
        private Object observer;
        private volatile boolean consumed;

        LyricsObserver(Object manager, long generation, Object playbackItem, Object liveData, Class<?> observerType) {
            this.manager = manager;
            this.generation = generation;
            this.playbackItem = playbackItem;
            this.liveData = liveData;
            this.observerType = observerType;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if ("hashCode".equals(name)) {
                return System.identityHashCode(proxy);
            }
            if ("equals".equals(name)) {
                return args != null && args.length == 1 && proxy == args[0];
            }
            if ("toString".equals(name)) {
                return BUILD_MARKER + "-observer";
            }
            if (!"onChanged".equals(name) || consumed || args == null || args.length == 0 || args[0] == null) {
                return null;
            }

            boolean claimed = false;
            try {
                Object pair = args[0];
                Object songInfoPtr = invokeRequired(pair, "component1");
                Object error = invokeRequired(pair, "component2");
                if (songInfoPtr == null && error == null) {
                    return null;
                }
                claimed = claim();
                if (!claimed) {
                    return null;
                }
                removeObserver();
                if (!isCurrent(manager, generation)) {
                    return null;
                }
                if (error != null) {
                    if (LYRIC_DEBUG) {
                        // component2() is an Object here, not a Throwable.
                        Log.w(LYRIC_LOG_TAG, "lyrics result error: " + error.getClass().getName()
                                + ": " + error);
                    }
                    finishLoad(manager, generation);
                    requestPublish(manager, "", "-1", STATUS_FAILED, generation);
                    retryLoadAfterFailure(manager, generation);
                } else if (songInfoPtr == null) {
                    String custom = stringValue(invokeOptional(playbackItem, "getCustomLyrics"));
                    if (custom.trim().isEmpty()) {
                        finishLoad(manager, generation);
                        requestPublish(manager, "", "-1", STATUS_NO_LYRICS, generation);
                    } else {
                        consumeRawLyrics(manager, generation, custom, controllerDuration(manager));
                        finishLoad(manager, generation);
                    }
                } else {
                    consumeSongInfo(manager, generation, songInfoPtr);
                    finishLoad(manager, generation);
                }
            } catch (Throwable ignored) {
                if (!claimed && !claim()) {
                    return null;
                }
                removeObserver();
                if (isCurrent(manager, generation)) {
                    finishLoad(manager, generation);
                    requestPublish(manager, "", "-1", STATUS_FAILED, generation);
                    retryLoadAfterFailure(manager, generation);
                }
            }
            return null;
        }

        void onTimeout() {
            if (!claim()) {
                return;
            }
            removeObserver();
            if (LYRIC_DEBUG) {
                Log.w(LYRIC_LOG_TAG, "lyrics result timeout " + BUILD_MARKER);
            }
            if (isCurrent(manager, generation)) {
                finishLoad(manager, generation);
                requestPublish(manager, "", "-1", STATUS_FAILED, generation);
                retryLoadAfterFailure(manager, generation);
            }
        }

        void cancel() {
            if (claim()) {
                removeObserver();
            }
        }

        private synchronized boolean claim() {
            if (consumed) {
                return false;
            }
            consumed = true;
            return true;
        }

        private void removeObserver() {
            try {
                Method remove = liveData.getClass().getMethod("removeObserver", observerType);
                remove.invoke(liveData, observer);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void consumeSongInfo(Object manager, long generation, Object songInfoPtr) throws Exception {
        Object songInfo = invokeRequired(songInfoPtr, "get");
        Object sections = invokeRequired(songInfo, "getSections");
        Class<?> lineAccessClass;
        try {
            lineAccessClass = Class.forName("com.apple.android.music.ttml.j");
        } catch (ClassNotFoundException e) {
            lineAccessClass = Class.forName("com.apple.android.music.ttml.i");
        }
        Object lineAccess = constructCompatible(lineAccessClass, sections);
        int count = intValue(invokeRequired(lineAccess, "b"), 0);
        ArrayList<Long> times = new ArrayList<Long>();
        ArrayList<String> texts = new ArrayList<String>();

        for (int index = 0; index < count; index++) {
            Object linePtr = invokeRequired(lineAccess, "a", Integer.valueOf(index));
            Object line = invokeRequired(linePtr, "get");
            long begin = Math.max(0L, longValue(invokeRequired(line, "getBegin"), 0L));
            String text = plainText(stringValue(invokeRequired(line, "getHtmlLineText")));
            appendLine(times, texts, begin, text);
        }

        long duration = controllerDuration(manager);
        if (duration <= 0L) {
            duration = longValue(invokeOptional(songInfo, "getDuration"), 0L);
        }
        publishLines(manager, generation, times, texts, duration);
    }

    private static void consumeRawLyrics(Object manager, long generation, String raw, long duration) {
        ArrayList<Long> times = new ArrayList<Long>();
        ArrayList<String> texts = new ArrayList<String>();
        String[] rows = raw.replace("\r", "").split("\n");
        for (String row : rows) {
            Matcher matcher = LRC_TIME.matcher(row);
            String clean = plainText(matcher.replaceAll(""));
            matcher.reset();
            boolean found = matcher.find();
            matcher.reset();
            if (!found && LRC_META_TAG.matcher(row.trim()).matches()) {
                // [ti:], [ar:], [offset:], [by:] ... are file metadata, not lyric text.
                continue;
            }
            while (matcher.find()) {
                long minutes = Long.parseLong(matcher.group(1));
                long seconds = Long.parseLong(matcher.group(2));
                long fraction = fractionMillis(matcher.group(3));
                appendLine(times, texts, minutes * 60000L + seconds * 1000L + fraction, clean);
            }
            if (!found) {
                // Untimed rows keep their own slot: folding every one of them onto time 0 would
                // collapse an entire unsynced lyric into a single line.
                addLine(times, texts, 0L, clean);
            }
        }
        publishLines(manager, generation, times, texts, duration);
    }

    private static void publishLines(Object manager, long generation, List<Long> sourceTimes,
                                     List<String> sourceTexts, long duration) {
        if (!isCurrent(manager, generation)) {
            return;
        }
        if (sourceTexts.isEmpty()) {
            requestPublish(manager, "", "-1", STATUS_NO_LYRICS, generation);
            return;
        }

        long[] times = new long[sourceTimes.size()];
        String[] texts = sourceTexts.toArray(new String[sourceTexts.size()]);
        boolean anyIncrease = false;
        boolean outOfOrder = false;
        for (int index = 0; index < times.length; index++) {
            times[index] = sourceTimes.get(index).longValue();
            if (index > 0 && times[index] > times[index - 1]) {
                anyIncrease = true;
            } else if (index > 0 && times[index] < times[index - 1]) {
                outOfOrder = true;
            }
        }
        if (times.length > 1 && outOfOrder) {
            // Sort instead of replacing every timestamp with a synthetic grid: the old fallback
            // threw away real sync spacing whenever a single line arrived out of order.
            sortTimeline(times, texts);
        }
        if (times.length > 1 && !anyIncrease) {
            // Genuinely untimed input (all stamps equal): spread the lines over the duration.
            long step = duration > 0L ? Math.max(1000L, duration / times.length) : 5000L;
            for (int index = 0; index < times.length; index++) {
                times[index] = index * step;
            }
        }
        int kept = mergeEqualTimes(times, texts);
        if (kept < times.length) {
            times = java.util.Arrays.copyOf(times, kept);
            texts = java.util.Arrays.copyOf(texts, kept);
        }

        StringBuilder lrc = new StringBuilder();
        for (int index = 0; index < texts.length; index++) {
            // Terminated, not merely separated: the trailing '\r' is what keeps the reader from
            // eating the last character of every row. See LRC_ROW_SEPARATOR.
            lrc.append(formatTime(times[index])).append(texts[index]).append(LRC_ROW_SEPARATOR);
        }

        String whole = lrc.toString();
        ClusterLyricsPaginator.Result cluster =
                ClusterLyricsPaginator.paginate(times, texts, duration);
        synchronized (STATE_LOCK) {
            if (!isCurrent(manager, generation)) {
                return;
            }
            lyricsState = new LyricsState(times, texts, whole,
                    cluster.times, cluster.texts, cluster.whole);
            loadRetryCount = 0;
        }
        String currentLine = lineForPosition(controllerPosition(manager), times, texts);
        requestPublish(manager, currentLine, whole, STATUS_SUCCESS, generation);
        MAIN.postDelayed(new LineTick(manager, generation), LINE_POLL_MS);
    }


    private static final class LineTick implements Runnable {
        private final Object manager;
        private final long generation;

        LineTick(Object manager, long generation) {
            this.manager = manager;
            this.generation = generation;
        }

        @Override
        public void run() {
            if (!isCurrent(manager, generation)) {
                return;
            }
            LyricsState state = lyricsState;
            long[] times = state.times;
            String[] texts = state.texts;
            if (times.length == 0 || texts.length == 0) {
                return;
            }
            long position = controllerPosition(manager);
            String currentLine = lineForPosition(position, times, texts);
            requestLinePublish(manager, currentLine, generation, false);
            MAIN.postDelayed(this, LINE_POLL_MS);
        }
    }

    /**
     * Alternates the heartbeat payload between {@code whole} and the same LRC with one zero-width
     * space after the first timestamp.
     *
     * <p>车联 re-parses a whole LRC only when its string differs from the last one it accepted
     * (jg/e.h0), so a head unit whose lyric view is stuck would swallow an identical heartbeat
     * forever - which is what makes a failed car need a reconnect instead of recovering on its
     * own. The two variants are visually identical and parse to the same rows, so alternating
     * them every heartbeat always gets through the dedupe without changing what is displayed.
     */
    private static String heartbeatPayload(String whole) {
        if (whole == null || whole.isEmpty()) {
            return whole;
        }
        if ((HEARTBEAT_SEQUENCE.incrementAndGet() & 1L) == 0L) {
            return whole;
        }
        int bracket = whole.indexOf(']');
        if (bracket < 0 || bracket + 1 >= whole.length()) {
            return whole;
        }
        return whole.substring(0, bracket + 1) + LRC_HEARTBEAT_MARK
                + whole.substring(bracket + 1);
    }

    private static void scheduleAtomicReplays(Object manager, long generation, String whole,
                                              int status, long stateSequence) {
        for (long delay : ATOMIC_REPLAY_DELAYS_MS) {
            MAIN.postDelayed(new AtomicReplayTask(manager, generation, whole,
                    status, stateSequence, false), delay);
        }
        MAIN.postDelayed(new AtomicReplayTask(manager, generation, whole,
                status, stateSequence, true), ATOMIC_KEEPALIVE_MS);
    }

    private static final class AtomicReplayTask implements Runnable {
        private final Object manager;
        private final long generation;
        private final String whole;
        private final int status;
        private final long stateSequence;
        private final boolean repeat;

        AtomicReplayTask(Object manager, long generation, String whole, int status,
                         long stateSequence, boolean repeat) {
            this.manager = manager;
            this.generation = generation;
            this.whole = whole;
            this.status = status;
            this.stateSequence = stateSequence;
            this.repeat = repeat;
        }

        @Override
        public void run() {
            String line;
            synchronized (STATE_LOCK) {
                if (!isCurrent(manager, generation)
                        || stateSequence != ATOMIC_STATE_SEQUENCE.get()
                        || status != atomicStatus
                        || !safeEquals(whole, atomicWhole)) {
                    return;
                }
                line = lastLine;
            }
            String lyric = status == STATUS_SUCCESS
                    ? (repeat ? heartbeatPayload(whole) : whole) : "";
            publishAtomicExtras(manager, line == null ? "" : line,
                    resolveAtomicMediaId(manager, generation), lyric, generation);
            if (repeat) {
                MAIN.postDelayed(this, ATOMIC_KEEPALIVE_MS);
            }
        }
    }

    private static void requestLinePublish(Object manager, String line, long generation) {
        requestLinePublish(manager, line, null, generation, false);
    }

    private static void requestLinePublish(Object manager, String line, long generation,
                                           boolean forceExtras) {
        requestLinePublish(manager, line, null, generation, forceExtras);
    }

    /**
     * Publishes a lyric-line extras update, deduplicating on both the car-unit line and the
     * cluster page. The cluster page is tracked separately because a single original lyric line
     * can span several seconds: without the extra check the dedup gate blocks every 250 ms tick
     * for that duration and META_LINE never advances to the next paginated cluster page.
     *
     * @param clusterLine the current cluster page (may be null to skip cluster-dedup check)
     */
    private static void requestLinePublish(Object manager, String line, String clusterLine,
                                           long generation, boolean forceExtras) {
        if (!isCurrent(manager, generation)) {
            return;
        }
        final String latestLine = line == null ? "" : line;
        final String latestCluster = clusterLine == null ? "" : clusterLine;
        synchronized (STATE_LOCK) {
            if (!forceExtras && lastStatus == STATUS_SUCCESS
                    && safeEquals(latestLine, lastLine)
                    && (clusterLine == null || safeEquals(latestCluster, lastClusterLine))) {
                return;
            }
            lastLine = latestLine;
            if (clusterLine != null) {
                lastClusterLine = latestCluster;
            }
            lastStatus = STATUS_SUCCESS;
        }
        // r51: no per-line session-Extras write; only the dedup state above is kept (lastLine is
        // still read by the Atomic replay/keepalive tasks).
    }

    private static void appendLine(List<Long> times, List<String> texts, long time, String text) {
        addLine(times, texts, time, text);
    }

    /**
     * Appends one collected row without folding it into the previous row. {@link #appendLine}
     * merges equal consecutive times into "a / b", which is right for a multi-stamp TTML row but
     * wrong for unsynced lyrics: every untimed row arrives at time 0, and merging them all would
     * leave a single line holding the whole song.
     */
    private static void addLine(List<Long> times, List<String> texts, long time, String text) {
        String clean = sanitizeLineText(text);
        if (clean.isEmpty()) {
            return;
        }
        times.add(Long.valueOf(time));
        texts.add(clean);
    }

    /** Insertion sort on the parallel arrays; stable, so equal times keep their order. */
    private static void sortTimeline(long[] times, String[] texts) {
        for (int index = 1; index < times.length; index++) {
            long time = times[index];
            String text = texts[index];
            int slot = index - 1;
            while (slot >= 0 && times[slot] > time) {
                times[slot + 1] = times[slot];
                texts[slot + 1] = texts[slot];
                slot--;
            }
            times[slot + 1] = time;
            texts[slot + 1] = text;
        }
    }

    /** Folds equal consecutive times into one "a / b" line; returns the surviving length. */
    private static int mergeEqualTimes(long[] times, String[] texts) {
        int kept = 0;
        for (int index = 0; index < times.length; index++) {
            if (kept > 0 && times[kept - 1] == times[index]) {
                texts[kept - 1] = texts[kept - 1] + " / " + texts[index];
                continue;
            }
            times[kept] = times[index];
            texts[kept] = texts[index];
            kept++;
        }
        return kept;
    }

    /**
     * One physical LRC row per lyric line, because the head unit parses the whole payload itself.
     * Embedded newlines (TTML {@code <br>}) and inline stamps turn one row into two, and the
     * second row then renders with no or a literal timestamp. LRC's "^" is not a break here:
     * 车联 turns it into a newline, so it is replaced with the lookalike fullwidth caret instead
     * of being deleted.
     */
    private static String sanitizeLineText(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replace('\r', ' ').replace('\n', ' ').replace('\u2028', ' ')
                .replace('\u2029', ' ').replace('^', '\uff3e');
        String withoutStamps = INLINE_TIME.matcher(flat).replaceAll(" ");
        return WHITESPACE_RUN.matcher(withoutStamps).replaceAll(" ").trim();
    }

    private static void requestPublish(final Object manager, final String line, final String whole,
                                       final int status, final long generation) {
        requestPublish(manager, line, whole, status, generation, false);
    }

    private static void requestPublish(final Object manager, final String line, final String whole,
                                       final int status, final long generation,
                                       final boolean forceMetadata) {
        if (!isCurrent(manager, generation)) {
            return;
        }
        synchronized (STATE_LOCK) {
            if (!forceMetadata && status == lastStatus && safeEquals(line, lastLine)
                    && safeEquals(whole, lastWhole)) {
                return;
            }
            lastLine = line;
            lastWhole = whole;
            lastStatus = status;
            boolean atomicNeeded = status != atomicStatus || !safeEquals(whole, atomicWhole);
            if (atomicNeeded) {
                atomicWhole = whole;
                atomicStatus = status;
                ATOMIC_STATE_SEQUENCE.incrementAndGet();
            }
            pendingManager = manager;
            pendingGeneration = generation;
            pendingForceMetadata = pendingForceMetadata || forceMetadata;
            pendingAtomicPublish = pendingAtomicPublish || atomicNeeded;
            if (publishQueued) {
                return;
            }
            publishQueued = true;
        }

        Runnable publish = new Runnable() {
            @Override
            public void run() {
                String latestLine;
                String latestWhole;
                int latestStatus;
                Object latestManager;
                long latestGeneration;
                boolean forceLatestMetadata;
                boolean publishLatestAtomic;
                long latestAtomicStateSequence;
                LyricsState latestLyricsState;
                synchronized (STATE_LOCK) {
                    latestManager = pendingManager;
                    latestGeneration = pendingGeneration;
                    latestLine = lastLine;
                    latestWhole = lastWhole;
                    latestStatus = lastStatus;
                    forceLatestMetadata = pendingForceMetadata;
                    publishLatestAtomic = pendingAtomicPublish;
                    latestAtomicStateSequence = ATOMIC_STATE_SEQUENCE.get();
                    latestLyricsState = lyricsState;
                    pendingForceMetadata = false;
                    pendingAtomicPublish = false;
                    publishQueued = false;
                }
                if (!isCurrent(latestManager, latestGeneration)) {
                    return;
                }
                String publishMediaId = resolveAtomicMediaId(latestManager, latestGeneration);
                try {
                    String latestClusterWhole = latestStatus == STATUS_SUCCESS
                            ? latestLyricsState.clusterWhole : latestWhole;
                    String latestClusterLine = latestStatus == STATUS_SUCCESS
                            ? lineForPosition(controllerPosition(latestManager),
                                    latestLyricsState.clusterTimes, latestLyricsState.clusterTexts)
                            : "";
                    boolean metadataNeeded = latestStatus != STATUS_LOADING && (forceLatestMetadata
                            || latestStatus != metadataStatus
                            || !safeEquals(latestClusterWhole, metadataWhole));
                    if (metadataNeeded && publishMetadata(latestManager, latestClusterLine,
                            latestClusterWhole,
                            latestStatus, latestGeneration)) {
                        synchronized (STATE_LOCK) {
                            if (isCurrent(latestManager, latestGeneration)) {
                                metadataWhole = latestClusterWhole;
                                metadataStatus = latestStatus;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                if (!isCurrent(latestManager, latestGeneration)) {
                    return;
                }
                if (publishLatestAtomic) {
                    String atomicLyric = latestStatus == STATUS_SUCCESS ? latestWhole : "";
                    publishAtomicExtras(latestManager, latestLine, publishMediaId,
                            atomicLyric, latestGeneration);
                    if (latestStatus != STATUS_LOADING) {
                        scheduleAtomicReplays(latestManager, latestGeneration, latestWhole,
                                latestStatus, latestAtomicStateSequence);
                    }
                }
            }
        };

        Handler handler = serviceHandler(manager);
        if (handler != null && Looper.myLooper() != handler.getLooper()) {
            handler.post(publish);
        } else {
            publish.run();
        }
    }

    /**
     * Never republishes MediaMetadata. Calling the playback manager's MediaItem publish path
     * (manager.I) rebuilds the session's MediaMetadata and resets the native PlaybackState, which
     * removes Atomic Player's progress bar and makes the cluster reload cover art. Both the car
     * head unit and the instrument cluster receive their lyrics through session Extras instead, and
     * the only MediaMetadata mutation is the in-place capability bit in
     * {@link #advertiseAtomicLyricSupport(Object)}.
     *
     * <p>Kept as an explicit no-op so the caller's dedupe bookkeeping stays intact and so a future
     * change does not silently reintroduce the MediaItem replacement.
     */
    private static boolean publishMetadata(Object manager, String line, String whole, int status,
                                           long generation) {
        return false;
    }

    /**
     * ORs the Atomic Player capability bits into the MediaItem's existing Metadata Extras in
     * place, so Apple Music's own native publish carries them. Mutating the existing Bundle
     * avoids replacing the MediaItem, which would reset the native progress bar and make the
     * cluster reload cover art.
     *
     * <p>The baseline bits are included alongside the lyric bit. Publishing the lyric bit alone
     * reports 8, which tells Atomic Player that bits 1, 2 and 4 are unsupported and leaves its
     * progress bar widget disabled; its own fallback for a cooperating player is 7.
     */
    /**
     * Finds Apple Music's own {@code MediaSessionCompat.Token} by walking object graph edges from
     * the session manager. Support-library class names survive obfuscation, so the token is matched
     * by type rather than by a guessed field name. Bounded in both depth and visit count.
     */
    private static Object findCompatToken(Object root, Class<?> tokenClass) {
        java.util.IdentityHashMap<Object, Boolean> seen = new java.util.IdentityHashMap<>();
        List<Object> level = new ArrayList<>();
        level.add(root);
        int visited = 0;
        for (int depth = 0; depth < 4 && !level.isEmpty(); depth++) {
            List<Object> next = new ArrayList<>();
            for (Object obj : level) {
                if (obj == null || seen.put(obj, Boolean.TRUE) != null || ++visited > 400) {
                    continue;
                }
                if (tokenClass.isInstance(obj)) {
                    return obj;
                }
                for (Method method : obj.getClass().getMethods()) {
                    if (method.getParameterTypes().length == 0
                            && tokenClass.isAssignableFrom(method.getReturnType())) {
                        try {
                            method.setAccessible(true);
                            Object token = method.invoke(obj);
                            if (token != null) {
                                return token;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
                for (Class<?> cursor = obj.getClass();
                        cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
                    for (Field field : cursor.getDeclaredFields()) {
                        if (field.getType().isPrimitive()
                                || Modifier.isStatic(field.getModifiers())) {
                            continue;
                        }
                        try {
                            field.setAccessible(true);
                            Object value = field.get(obj);
                            if (value != null && !(value instanceof String)) {
                                next.add(value);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            level = next;
        }
        return null;
    }

    /**
     * Reads Apple Music's session the way Atomic Player reads it: through a MediaControllerCompat
     * built from the session's own compat token. This is deliberately not self-referential - it
     * reports the legacy metadata and PlaybackState the session actually exposes, rather than the
     * Bundle this helper wrote.
     */
    private static String probeSessionAsAtomicSees(Object manager) {
        // Probe multiple token paths in a single call so one APK install surfaces all
        // the diagnostic data we need. Each path is independent and failures are silent.
        StringBuilder diag = new StringBuilder();
        Object token = null;

        // Path A: I3.l.e() – the static getter Apple Music's own MediaRouter dialogs use.
        // Decoded from smali: .method public static e()
        //   Landroid/support/v4/media/session/MediaSessionCompat$Token;
        // Returns null when the internal singleton I3.l.c is not yet initialised.
        String pathA = "null";
        try {
            Class<?> tokenSource = Class.forName("I3.l");
            // Also check the singleton field state for timing diagnosis
            Field c = tokenSource.getDeclaredField("c");
            c.setAccessible(true);
            Object singleton = c.get(null);
            pathA = singleton == null ? "sing=null" : "sing=ok";
            Object t = invokeStaticOptional(tokenSource, "e");
            if (t != null) { token = t; pathA = "ok"; }
        } catch (Throwable ex) {
            pathA = "exc:" + ex.getClass().getSimpleName();
        }

        // Path B: manager.a (k0) → field h (MediaPlayerController, confirmed in smali) → walk
        String pathB = "skip";
        if (token == null) {
            try {
                Object sm = getFieldValue(manager, "a");      // P.a = k0
                Object mpc = getFieldValue(sm, "h");          // k0.h = MediaPlayerController
                Class<?> tclass = Class.forName(
                        "android.support.v4.media.session.MediaSessionCompat$Token");
                token = findCompatToken(mpc, tclass);
                pathB = token != null ? "ok" : "null";
            } catch (Throwable ex) {
                pathB = "exc:" + ex.getClass().getSimpleName();
            }
        }

        // Path C: k0 field b (LE3/P1$b = MediaLibrarySession) → walk
        String pathC = "skip";
        if (token == null) {
            try {
                Object sm = getFieldValue(manager, "a");      // P.a = k0
                Object sess = getFieldValue(sm, "b");         // k0.b = E3.P1$b
                Class<?> tclass = Class.forName(
                        "android.support.v4.media.session.MediaSessionCompat$Token");
                token = findCompatToken(sess, tclass);
                pathC = token != null ? "ok" : "null";
            } catch (Throwable ex) {
                pathC = "exc:" + ex.getClass().getSimpleName();
            }
        }

        // Path D: search k0.b (Media3 MediaLibrarySession) for the *framework* token
        // android.media.session.MediaSession$Token. MediaControllerCompat accepts that
        // directly via its second constructor. The compat token (I3.l.e) is never set
        // during local playback; the framework token always is.
        String pathD = "skip";
        Object frameworkToken = null;
        if (token == null) {
            try {
                Object sm = getFieldValue(manager, "a");      // P.a = k0
                Object sess = getFieldValue(sm, "b");         // k0.b = E3.P1$b
                Class<?> fwTokenClass = Class.forName(
                        "android.media.session.MediaSession$Token");
                frameworkToken = findCompatToken(sess, fwTokenClass);
                pathD = frameworkToken != null ? "ok" : "null";
            } catch (Throwable ex) {
                pathD = "exc:" + ex.getClass().getSimpleName();
            }
        }

        diag.append("D1 A=").append(pathA)
            .append(" B=").append(pathB)
            .append(" C=").append(pathC)
            .append(" D=").append(pathD);

        // Build a controller from whichever token worked.
        // MediaControllerCompat's constructor parameter type is obfuscated and can't be
        // matched by reflection. Use the standard framework MediaController instead --
        // it accepts android.media.session.MediaSession$Token directly, has the same
        // getMetadata()/getPlaybackState() surface, and is not obfuscated.
        Object controllerToUse = null;
        if (frameworkToken != null) {
            try {
                android.media.session.MediaController fwCtl =
                        new android.media.session.MediaController(
                                appleApplication(),
                                (android.media.session.MediaSession.Token) frameworkToken);
                controllerToUse = fwCtl;
            } catch (Throwable ex) {
                diag.append(" ctlErr:").append(ex.getClass().getSimpleName());
            }
        } else if (token != null) {
            // Compat token path: try scanning constructors as before but accept any 2-arg ctor
            try {
                Class<?> controllerClass = Class.forName(
                        "android.support.v4.media.session.MediaControllerCompat");
                android.content.Context ctx = appleApplication();
                for (Constructor<?> ctor : controllerClass.getDeclaredConstructors()) {
                    Class<?>[] pt = ctor.getParameterTypes();
                    if (pt.length == 2 && pt[0].isInstance(ctx)) {
                        try {
                            ctor.setAccessible(true);
                            controllerToUse = ctor.newInstance(ctx, token);
                            break;
                        } catch (Throwable ignored) {
                        }
                    }
                }
                if (controllerToUse == null) diag.append(" ctlErr:noCtor");
            } catch (Throwable ex) {
                diag.append(" ctlErr:").append(ex.getClass().getSimpleName());
            }
        }

        if (controllerToUse == null) {
            return diag.toString();
        }

        try {
            Object metadata = invokeOptional(controllerToUse, "getMetadata");
            long metaDuration = -1L;
            long metaSupport = -1L;
            int metaKeys = -1;
            boolean metaHasLine = false;
            if (metadata != null) {
                metaDuration = longValue(invokeOptional(metadata, "getLong", PUBLIC_DURATION), -1L);
                metaSupport = longValue(invokeOptional(metadata, "getLong", ATOMIC_SUPPORT_EVENTS), -1L);
                Object ks = invokeOptional(metadata, "keySet");
                if (ks instanceof java.util.Set) {
                    metaKeys = ((java.util.Set<?>) ks).size();
                    metaHasLine = ((java.util.Set<?>) ks).contains("ucar.media.metadata.LYRICS_LINE");
                }
            }

            Object state = invokeOptional(controllerToUse, "getPlaybackState");
            long statePos = -1L; long stateAct = -1L; int stateSt = -1;
            if (state != null) {
                statePos = longValue(invokeOptional(state, "getPosition"), -1L);
                stateAct = longValue(invokeOptional(state, "getActions"), -1L);
                stateSt = intValue(invokeOptional(state, "getState"), -1);
            }

            diag.append(" meta=").append(metadata != null ? "y" : "n")
                .append(" ps=").append(state != null ? "y" : "n").append('\n');
            diag.append("[00:00.30]D2 mDUR=").append(metaDuration)
                .append(" mSE=").append(metaSupport).append('\n');
            diag.append("[00:00.60]D3 psST=").append(stateSt)
                .append(" psPOS=").append(statePos)
                .append(" psACT=").append(Long.toHexString(stateAct)).append('\n');
            diag.append("[00:00.90]D4 keys=").append(metaKeys)
                .append(" ucarLine=").append(metaHasLine ? "y" : "n").append('\n');

            // D5: Read the same DURATION through the compat layer by converting the framework
            // token to a compat token via MediaSessionCompat.Token.fromToken(). This is the
            // exact path Atomic's c0 takes via MediaBrowserCompat -> MediaControllerCompat,
            // so if this value differs from mDUR above, that explains the missing progress bar.
            long compatDUR = -2L;
            String compatCtlStatus = "skip";
            try {
                Class<?> compatTokenClass = Class.forName(
                        "android.support.v4.media.session.MediaSessionCompat$Token");
                Object compatToken = invokeStaticOptional(compatTokenClass, "fromToken", frameworkToken);
                compatCtlStatus = compatToken != null ? "tok=y" : "tok=null";
                if (compatToken != null) {
                    Class<?> controllerCompatClass = Class.forName(
                            "android.support.v4.media.session.MediaControllerCompat");
                    // Print actual ctor param types so we know the exact signature next time
                    StringBuilder ctorTypes = new StringBuilder();
                    for (Constructor<?> ctor : controllerCompatClass.getDeclaredConstructors()) {
                        if (ctor.getParameterTypes().length == 2) {
                            ctorTypes.append(ctor.getParameterTypes()[1].getSimpleName()).append(',');
                        }
                    }
                    compatCtlStatus += " ctorP2=[" + ctorTypes + "]";
                    // Try each 2-arg ctor regardless of param type
                    Object compatCtl = null;
                    for (Constructor<?> ctor : controllerCompatClass.getDeclaredConstructors()) {
                        Class<?>[] pt = ctor.getParameterTypes();
                        if (pt.length == 2) {
                            try {
                                ctor.setAccessible(true);
                                compatCtl = ctor.newInstance(appleApplication(), compatToken);
                                break;
                            } catch (Throwable ignored) {}
                        }
                    }
                    if (compatCtl != null) {
                        Object compatMeta = invokeOptional(compatCtl, "getMetadata");
                        if (compatMeta != null) {
                            compatDUR = longValue(
                                    invokeOptional(compatMeta, "getLong", PUBLIC_DURATION), -1L);
                        }
                        compatCtlStatus += " ok";
                    } else {
                        compatCtlStatus += " noCtl";
                    }
                }
            } catch (Throwable ex) {
                compatCtlStatus = "exc:" + ex.getClass().getSimpleName();
            }
            diag.append("[00:01.20]D5e compat=").append(compatCtlStatus)
                .append(" cDUR=").append(compatDUR);
        } catch (Throwable ex) {
            diag.append(" readErr:").append(ex.getClass().getSimpleName());
        }
        return diag.toString();
    }

    /** Builds the LRC-formatted probe header, computed once per track. */
    private static String diagnosticHeader(Object manager, long generation) {
        String probe = sessionProbeDiag;
        if (sessionProbeGeneration != generation || probe.isEmpty()) {
            probe = probeSessionAsAtomicSees(manager);
            sessionProbeDiag = probe;
            sessionProbeGeneration = generation;
        }
        long ourSupport = -1L;
        long ourDuration = -1L;
        try {
            Object mediaItem = currentMediaItem(manager);
            Object metadata = getFieldValue(mediaItem, "d");
            Bundle extras = getMetadataExtras(metadata);
            if (extras != null) {
                ourSupport = longValue(extras.get(ATOMIC_SUPPORT_EVENTS), -1L);
                ourDuration = longValue(extras.get(PUBLIC_DURATION), -1L);
            }
        } catch (Throwable ignored) {
        }
        return "[00:00.00]" + probe + '\n'
                + "[00:01.20]D5 ourSE=" + ourSupport + " ourDUR=" + ourDuration + '\n'
                + "[00:01.50]D6 " + atomicConnectDiag + '\n';
    }

    private static boolean advertiseAtomicLyricSupport(Object mediaItem) throws Exception {
        if (mediaItem == null) {
            return false;
        }
        Object metadata = getFieldValue(mediaItem, "d");
        if (metadata == null) {
            return false;
        }
        Bundle extras = getMetadataExtras(metadata);
        if (extras == null) {
            return false;
        }
        long supportEvents = longValue(extras.get(ATOMIC_SUPPORT_EVENTS), 0L);
        extras.putLong(ATOMIC_SUPPORT_EVENTS, supportEvents
                | ATOMIC_BASELINE_SUPPORT_EVENTS | ATOMIC_LYRIC_SUPPORT_EVENT
                | ATOMIC_SEEK_SUPPORT_EVENT | ATOMIC_FAVORITE_SUPPORT_EVENT
                | ATOMIC_CURRENT_LIST_SUPPORT_EVENT);
        return true;
    }

    private static boolean matchesExpectedMedia(Object manager, long generation, Bundle extras) {
        if (!isCurrent(manager, generation)) {
            return false;
        }
        long expectedQueueId = currentExpectedQueueId;
        return expectedQueueId > 0L && extras != null
                && extras.getLong(APPLE_QUEUE_ID, 0L) == expectedQueueId;
    }

    private static boolean metadataHasAtomicSupport(Object manager, long generation) {
        try {
            Object mediaItem = currentMediaItem(manager);
            if (mediaItem == null) {
                return false;
            }
            Object metadata = getFieldValue(mediaItem, "d");
            Bundle extras = getMetadataExtras(metadata);
            // Only the capability bit lives in MediaMetadata. The ucar cluster keys travel through
            // session Extras, so requiring them here would never be satisfied and would retrigger
            // the reapply loop forever.
            return extras != null
                    && matchesExpectedMedia(manager, generation, extras)
                    && (longValue(extras.get(ATOMIC_SUPPORT_EVENTS), 0L)
                            & ATOMIC_LYRIC_SUPPORT_EVENT) != 0L;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void publishAtomicClear(Object manager, String mediaId, long generation) {
        dispatchSessionExtras(manager, generation, mediaId == null ? "" : mediaId, "");
    }

    private static void publishAtomicExtras(Object manager, String line, String mediaId,
                                            String whole, long generation) {
        dispatchSessionExtras(manager, generation, mediaId == null ? "" : mediaId, whole);
    }

    private static void dispatchSessionExtras(final Object manager, final long generation,
                                              final String mediaId, final String whole) {
        if (!isCurrent(manager, generation)) {
            return;
        }
        Runnable publish = new Runnable() {
            @Override
            public void run() {
                publishSessionExtras(manager, generation, mediaId, whole);
            }
        };
        Handler handler = serviceHandler(manager);
        if (handler != null && Looper.myLooper() != handler.getLooper()) {
            handler.post(publish);
        } else {
            publish.run();
        }
    }

    private static void publishSessionExtras(Object manager, long generation,
                                             String mediaId, String whole) {
        if (!isCurrent(manager, generation)) {
            return;
        }
        try {
            Object sessionManager = getFieldValue(manager, "a");
            Bundle extras = new Bundle();
            String safeWhole = whole == null ? "" : whole;

            // r51: session Extras are written only for the track-change clear (action + empty
            // lyric), the whole-LRC event and its heartbeat. Per-line updates used to push an
            // empty Bundle here as a "heartbeat". Media3 merges stored extras into every
            // setExtras (l0.j copies the stored extras first, m4607e stores the merged copy
            // back), so that tick could only re-broadcast the previous lrc_change - which 车联
            // drops on exact-string dedup - while other component versions read an empty Bundle
            // as "no lyrics" (the 7tattoo/vivo-car-atomic-lyrics skill reports exactly that).
            // Nothing needs it: the head unit, the cluster and the Atomic widget all cut their
            // own lines out of the whole LRC.
            extras.putString(ATOMIC_ACTION_KEY, ATOMIC_LRC_CHANGE);
            extras.putString(ATOMIC_MEDIA_ID, mediaId == null ? "" : mediaId);
            extras.putString(ATOMIC_LYRIC, DIAGNOSTIC_MODE
                    ? diagnosticHeader(manager, generation) + safeWhole
                    : safeWhole);
            if (!isCurrent(manager, generation)) {
                return;
            }
            if (LYRIC_DEBUG) {
                // Empty mediaId is dropped outright by 车联 (eg/l.onExtrasChanged) - the single
                // most common reason a track shows no lyrics at all, so make it visible.
                Log.i(LYRIC_LOG_TAG, "lrc_change mediaId=" + (mediaId == null ? "" : mediaId)
                        + " len=" + safeWhole.length() + " gen=" + generation);
            }
            invokeRequired(sessionManager, "j", extras);
        } catch (Throwable error) {
            if (LYRIC_DEBUG) {
                Log.w(LYRIC_LOG_TAG, "lrc_change failed", error);
            }
        }
    }

    private static boolean isExpectedAtomicMediaId(String mediaId, long generation) {
        synchronized (STATE_LOCK) {
            return generation == GENERATION.get()
                    && currentAtomicMediaIdGeneration == generation
                    && currentAtomicMediaId.equals(mediaId);
        }
    }

    private static Object currentPlaybackItem(Object manager) throws Exception {
        Object mediaItem = currentMediaItem(manager);
        if (mediaItem == null) {
            return null;
        }
        Object metadata = getFieldValue(mediaItem, "d");
        if (metadata == null) return null;
        Class<?> playbackItem = null;
        try {
            playbackItem = Class.forName("com.apple.android.music.model.PlaybackItem");
        } catch (ClassNotFoundException ignored) {
        }
        for (String name : new String[]{"com.apple.android.music.player.M",
                "com.apple.android.music.player.N",
                "com.apple.android.music.player.Q", "com.apple.android.music.player.P",
                "com.apple.android.music.player.O"}) {
            Class<?> converter;
            try {
                converter = Class.forName(name);
            } catch (ClassNotFoundException ignored) {
                continue;
            }
            Method method = lookupMethod(converter, "b", new Object[]{metadata}, true);
            // 1614 player.N is the playback manager; only a real metadata -> PlaybackItem
            // converter (player.M) may run, never a same-named static helper with another result.
            if (method == null || (playbackItem != null
                    ? !playbackItem.isAssignableFrom(method.getReturnType())
                    : method.getReturnType().isPrimitive())) continue;
            return method.invoke(null, metadata);
        }
        return null;
    }

    private static Object currentMediaItem(Object manager) throws Exception {
        // Apple Music 7 renamed the MediaItem getter from a() to c(). Keep the old
        // target as a fallback so the same helper can still be loaded on 6.5.x.
        Object item = invokeOptional(manager, "c");
        return item != null ? item : invokeRequired(manager, "a");
    }

    private static Application appleApplication() throws Exception {
        Class<?> companion = Class.forName("com.apple.android.music.AppleMusicApplication$a");
        Object application = invokeStaticOptional(companion, "c");
        if (!(application instanceof Application)) {
            application = invokeStaticOptional(companion, "a");
        }
        if (!(application instanceof Application)) {
            throw new IllegalStateException("Apple Music application is unavailable");
        }
        return (Application) application;
    }

    private static long controllerPosition(Object manager) {
        return controllerLong(manager, "getCurrentPosition");
    }

    private static long controllerDuration(Object manager) {
        long dur = extractDurationFromItem(currentQueueItem);
        if (dur > 0L) {
            lastKnownDuration = dur;
            return dur;
        }
        dur = extractDurationFromItem(currentPlaybackItem);
        if (dur > 0L) {
            lastKnownDuration = dur;
            return dur;
        }
        dur = controllerLong(manager, "getDuration");
        if (dur > 0L) {
            lastKnownDuration = dur;
            return dur;
        }
        return lastKnownDuration;
    }

    private static long extractDurationFromItem(Object queueOrPlayerItem) {
        if (queueOrPlayerItem == null) return 0L;
        long dur = longValue(invokeOptional(queueOrPlayerItem, "getDuration"), 0L);
        if (dur > 0L) return dur;
        dur = longValue(invokeOptional(queueOrPlayerItem, "getDurationInMillis"), 0L);
        if (dur > 0L) return dur;
        Object innerItem = invokeOptional(queueOrPlayerItem, "getItem");
        if (innerItem != null) {
            dur = longValue(invokeOptional(innerItem, "getDuration"), 0L);
            if (dur > 0L) return dur;
            dur = longValue(invokeOptional(innerItem, "getDurationInMillis"), 0L);
            if (dur > 0L) return dur;
        }
        return 0L;
    }

    private static long controllerLong(Object manager, String method) {
        try {
            Object sessionManager = getFieldValue(manager, "a");
            Object controller = getFieldValue(sessionManager, "h");
            return longValue(invokeRequired(controller, method), 0L);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static Handler serviceHandler(Object manager) {
        try {
            Object handler = getFieldValue(manager, "b");
            return handler instanceof Handler ? (Handler) handler : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String queueKey(Object queueItem) {
        if (queueItem == null) {
            return "";
        }
        long queueId = longValue(invokeOptional(queueItem, "getPlaybackQueueId"), 0L);
        if (queueId > 0L) {
            return "queue:" + queueId;
        }
        Object item = invokeOptional(queueItem, "getItem");
        String id = stringValue(invokeOptional(item, "getSubscriptionStoreId"));
        if (id.isEmpty()) {
            id = stringValue(invokeOptional(item, "getPersistentId"));
        }
        if (!id.isEmpty()) {
            return "item:" + id;
        }
        String title = stringValue(invokeOptional(item, "getTitle"));
        return title.isEmpty() ? "" : "title:" + title;
    }

    private static String queueMediaId(Object queueItem) {
        Object item = invokeOptional(queueItem, "getItem");
        String id = stringValue(invokeOptional(item, "getSubscriptionStoreId"));
        if (id.isEmpty()) {
            long persistentId = longValue(invokeOptional(item, "getPersistentId"), 0L);
            if (persistentId != 0L) {
                id = String.valueOf(persistentId);
            }
        }
        return id;
    }

    private static String resolveAtomicMediaId(Object manager, long generation) {
        if (!isCurrent(manager, generation)) {
            return "";
        }
        String resolved = "";
        String fallback;
        Object playbackItem;
        long expectedQueueId;
        synchronized (STATE_LOCK) {
            if (!isCurrent(manager, generation)) {
                return "";
            }
            playbackItem = currentPlaybackItemGeneration == generation ? currentPlaybackItem : null;
            expectedQueueId = currentExpectedQueueId;
            fallback = currentAtomicMediaIdGeneration == generation ? currentAtomicMediaId : "";
        }
        if (expectedQueueId <= 0L) {
            return fallback;
        }

        try {
            Object mediaItem = currentMediaItem(manager);
            Object metadata = getFieldValue(mediaItem, "d");
            Bundle extras = getMetadataExtras(metadata);
            long queueId = extras == null ? 0L : extras.getLong(APPLE_QUEUE_ID, 0L);
            if (queueId == expectedQueueId) {
                resolved = stringValue(extras.getString(PUBLIC_MEDIA_ID));
                if (resolved.isEmpty()) {
                    resolved = stringValue(extras.getString(APPLE_MEDIA_ID));
                }
                if (resolved.isEmpty()) {
                    resolved = stringValue(getFieldValue(mediaItem, "a"));
                }
            }
        } catch (Throwable ignored) {
        }
        long playbackQueueId = longValue(invokeOptional(playbackItem, "getQueueId"), 0L);
        if (resolved.isEmpty() && playbackItem != null && playbackQueueId == expectedQueueId) {
            resolved = playbackItemMediaId(playbackItem);
        }

        synchronized (STATE_LOCK) {
            if (!isCurrent(manager, generation)) {
                return "";
            }
            if (currentExpectedQueueId != expectedQueueId) {
                return currentAtomicMediaIdGeneration == generation ? currentAtomicMediaId : "";
            }
            if (!resolved.isEmpty()) {
                currentAtomicMediaId = resolved;
                currentAtomicMediaIdGeneration = generation;
            }
            return currentAtomicMediaIdGeneration == generation ? currentAtomicMediaId : "";
        }
    }

    private static String playbackItemMediaId(Object playbackItem) {
        String id = stringValue(invokeOptional(playbackItem, "getSubscriptionStoreId"));
        if (id.isEmpty()) {
            id = stringValue(invokeOptional(playbackItem, "getId"));
        }
        if (id.isEmpty()) {
            long persistentId = longValue(invokeOptional(playbackItem, "getPersistentId"), 0L);
            if (persistentId != 0L) {
                id = String.valueOf(persistentId);
            }
        }
        return id;
    }

    private static String lineForPosition(long position, long[] times, String[] texts) {
        int low = 0;
        int high = times.length - 1;
        int result = -1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            if (times[middle] <= position) {
                result = middle;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return result >= 0 && result < texts.length ? texts[result] : "";
    }

    private static String formatTime(long millis) {
        long safe = Math.min(Math.max(0L, millis), LRC_MAX_MILLIS);
        long minutes = safe / 60000L;
        long seconds = (safe % 60000L) / 1000L;
        long centiseconds = (safe % 1000L) / 10L;
        return String.format(Locale.US, "[%02d:%02d.%02d]", minutes, seconds, centiseconds);
    }

    private static long fractionMillis(String fraction) {
        if (fraction == null || fraction.isEmpty()) {
            return 0L;
        }
        if (fraction.length() == 1) {
            return Long.parseLong(fraction) * 100L;
        }
        if (fraction.length() == 2) {
            return Long.parseLong(fraction) * 10L;
        }
        return Long.parseLong(fraction.substring(0, 3));
    }

    private static String plainText(String html) {
        if (html == null || html.isEmpty()) {
            return "";
        }
        try {
            return Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).toString().replace('\u00a0', ' ').trim();
        } catch (Throwable ignored) {
            return html.replaceAll("<[^>]+>", "").trim();
        }
    }

    private static boolean isCurrent(Object manager, long generation) {
        return manager != null && manager == currentManager && generation == GENERATION.get();
    }

    private static void resetPublishCache() {
        synchronized (STATE_LOCK) {
            lyricsState = EMPTY_LYRICS;
            lastLine = null;
            lastClusterLine = null;
            lastWhole = null;
            lastStatus = Integer.MIN_VALUE;
            metadataWhole = null;
            metadataStatus = Integer.MIN_VALUE;
            pendingForceMetadata = false;
            pendingAtomicPublish = false;
            activeLoadGeneration = -1L;
            activeLoadManager = null;
            loadRetryCount = 0;
            currentPlaybackItemGeneration = -1L;
            currentAtomicMediaId = "";
            if (DIAGNOSTIC_MODE) {
                sessionProbeDiag = "";
                sessionProbeGeneration = -1L;
                // atomicConnectDiag intentionally NOT reset: Atomic Player stays connected
                // across track changes. Only trackStartUptime resets so timestamps are
                // relative to the new track.
                trackStartUptime = android.os.SystemClock.uptimeMillis();
            }
            currentAtomicMediaIdGeneration = -1L;
            atomicWhole = null;
            atomicStatus = Integer.MIN_VALUE;
            ATOMIC_EVENT_SEQUENCE.incrementAndGet();
            ATOMIC_STATE_SEQUENCE.incrementAndGet();
        }
    }

    private static boolean safeEquals(Object left, Object right) {
        return left == right || (left != null && left.equals(right));
    }

    private static Object invokeRequired(Object target, String name, Object... args) throws Exception {
        if (target == null) {
            throw new NullPointerException(name + " target");
        }
        Method method = findCompatibleMethod(target.getClass(), name, args, false);
        return method.invoke(target, args);
    }

    /** Optional calls never throw: a cached miss is a plain null lookup, not an exception. */
    private static Object invokeOptional(Object target, String name, Object... args) {
        if (target == null) return null;
        Method method = lookupMethod(target.getClass(), name, args, false);
        if (method == null) return null;
        try {
            return method.invoke(target, args);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object invokeStaticOptional(Class<?> type, String name, Object... args) {
        Method method = lookupMethod(type, name, args, true);
        if (method == null) return null;
        try {
            return method.invoke(null, args);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean hasMethod(Class<?> type, String name, Object... args) {
        return lookupMethod(type, name, args, false) != null;
    }

    private static Method findCompatibleMethod(Class<?> type, String name, Object[] args, boolean requireStatic)
            throws NoSuchMethodException {
        Method method = lookupMethod(type, name, args, requireStatic);
        if (method == null) throw new NoSuchMethodException(type.getName() + "." + name);
        return method;
    }

    private static Method lookupMethod(Class<?> type, String name, Object[] args, boolean requireStatic) {
        if (type == null) return null;
        StringBuilder keyBuilder = new StringBuilder(type.getName()).append('#').append(name)
                .append('#').append(args.length).append('#').append(requireStatic);
        for (Object arg : args) {
            keyBuilder.append('#').append(arg == null ? "null" : arg.getClass().getName());
        }
        String cacheKey = keyBuilder.toString();
        Method cached = METHOD_CACHE.get(cacheKey);
        if (cached != null) {
            return cached == NO_SUCH_METHOD_MARKER ? null : cached;
        }

        try {
            for (Class<?> cursor = type; cursor != null; cursor = cursor.getSuperclass()) {
                Method[] methods = cursor.getDeclaredMethods();
                for (Method method : methods) {
                    if (!method.getName().equals(name) || method.getParameterTypes().length != args.length) {
                        continue;
                    }
                    if (requireStatic && !Modifier.isStatic(method.getModifiers())) {
                        continue;
                    }
                    if (parametersMatch(method.getParameterTypes(), args)) {
                        method.setAccessible(true);
                        METHOD_CACHE.put(cacheKey, method);
                        return method;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (NO_SUCH_METHOD_MARKER != null) {
            METHOD_CACHE.put(cacheKey, NO_SUCH_METHOD_MARKER);
        }
        return null;
    }

    private static boolean parametersMatch(Class<?>[] parameterTypes, Object[] args) {
        for (int index = 0; index < parameterTypes.length; index++) {
            Object argument = args[index];
            if (argument == null) {
                if (parameterTypes[index].isPrimitive()) {
                    return false;
                }
                continue;
            }
            Class<?> parameter = wrap(parameterTypes[index]);
            if (!parameter.isInstance(argument)) {
                return false;
            }
        }
        return true;
    }

    private static Class<?> wrap(Class<?> type) {
        if (!type.isPrimitive()) {
            return type;
        }
        if (type == Integer.TYPE) return Integer.class;
        if (type == Long.TYPE) return Long.class;
        if (type == Boolean.TYPE) return Boolean.class;
        if (type == Float.TYPE) return Float.class;
        if (type == Double.TYPE) return Double.class;
        if (type == Short.TYPE) return Short.class;
        if (type == Byte.TYPE) return Byte.class;
        if (type == Character.TYPE) return Character.class;
        return type;
    }

    private static Object constructCompatible(Class<?> type, Object argument) throws Exception {
        for (Constructor<?> constructor : type.getDeclaredConstructors()) {
            Class<?>[] parameters = constructor.getParameterTypes();
            if (parameters.length == 1 && (argument == null || wrap(parameters[0]).isInstance(argument))) {
                constructor.setAccessible(true);
                return constructor.newInstance(argument);
            }
        }
        throw new NoSuchMethodException(type.getName() + " constructor");
    }

    private static Object getFieldValue(Object target, String name) throws Exception {
        Field field = findField(target.getClass(), name);
        return field.get(target);
    }

    private static Object getFieldValueQuietly(Object target, String name) {
        if (target == null || name == null) return null;
        Field field = lookupField(target.getClass(), name);
        if (field == null) return null;
        try {
            return field.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        Field field = lookupField(type, name);
        if (field == null) throw new NoSuchFieldException(type.getName() + "." + name);
        return field;
    }

    private static Field lookupField(Class<?> type, String name) {
        String cacheKey = type.getName() + "#" + name;
        Field cached = FIELD_CACHE.get(cacheKey);
        if (cached != null) {
            return cached == NO_SUCH_FIELD_MARKER ? null : cached;
        }

        for (Class<?> cursor = type; cursor != null; cursor = cursor.getSuperclass()) {
            try {
                Field field = cursor.getDeclaredField(name);
                field.setAccessible(true);
                FIELD_CACHE.put(cacheKey, field);
                return field;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
                break;
            }
        }
        if (NO_SUCH_FIELD_MARKER != null) {
            FIELD_CACHE.put(cacheKey, NO_SUCH_FIELD_MARKER);
        }
        return null;
    }

    private static Bundle getMetadataExtras(Object metadata) {
        if (metadata == null) {
            return null;
        }
        for (String fieldName : new String[]{"J", "I"}) {
            Object extras = getFieldValueQuietly(metadata, fieldName);
            if (extras instanceof Bundle) {
                return (Bundle) extras;
            }
        }
        return null;
    }

    private static boolean booleanValue(Object value) {
        return value instanceof Boolean && ((Boolean) value).booleanValue();
    }

    private static int intValue(Object value, int fallback) {
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    private static long longValue(Object value, long fallback) {
        return value instanceof Number ? ((Number) value).longValue() : fallback;
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * Atomic Player's cooperation controller browses the app's MediaBrowserService with the
     * parentId {@code "vivomusicmix_current_list"} and turns each child's MediaDescription into a
     * song (mediaId, title, subtitle); the last child's extras {@code vivomusicmix_key_has_more}
     * and {@code vivomusicmix_key_media_page} drive paging. Apple Music implements no such root,
     * so the widget's playlist page has only ever been empty for us. r56 answers that one root
     * with the current playback queue, read since r57 from the controller. The generic
     * controller and the favorite/local roots have no Apple Music model and stay empty.
     */
    public static List<android.media.browse.MediaBrowser.MediaItem> vivoBrowseChildren(
            String parentId) {
        ArrayList<android.media.browse.MediaBrowser.MediaItem> items =
                new ArrayList<android.media.browse.MediaBrowser.MediaItem>();
        if (!ATOMIC_CURRENT_LIST.equals(parentId)) {
            return items;
        }
        // The playback manager (O) has no queue methods; the controller lives at O.a(k0).h.
        Object controller = playbackController(currentManager);
        List<Object> queue = atomicQueueItems(controller);
        Log.w(TITLE_LOG_TAG, "vivo-browse controller=" + (controller != null)
                + " size=" + queue.size());
        int index = 0;
        for (Object entry : queue) {
            if (entry == null) {
                continue;
            }
            Object item = invokeOptional(entry, "getItem");
            String id = rowMediaId(entry, index++);
            String title = stringValue(invokeOptional(item, "getTitle"));
            String artist = ChineseConverter.toSimplified(
                    stringValue(invokeOptional(item, "getArtistName")));
            if (title.isEmpty() && artist.isEmpty() && id.startsWith("vivo")) {
                continue;
            }
            android.media.MediaDescription.Builder builder =
                    new android.media.MediaDescription.Builder()
                            .setMediaId(id)
                            .setTitle(title.isEmpty() ? " " : title);
            if (!artist.isEmpty()) {
                builder.setSubtitle(artist);
            }
            items.add(new android.media.browse.MediaBrowser.MediaItem(
                    builder.build(),
                    android.media.browse.MediaBrowser.MediaItem.FLAG_PLAYABLE));
        }
        Log.w(TITLE_LOG_TAG, "vivo-browse built=" + items.size());
        return items;
    }

    /**
     * Turns Atomic's playFromMediaId on a current-list row into a jump inside the live queue.
     * True means handled: the c0.d hook then fails onSetMediaItems, which the legacy session
     * ignores, instead of letting stock replace the whole queue with that single track.
     * skipToQueueItemWithId resumes playback itself.
     */
    public static boolean onAtomicListPlay(Object connection, Object mediaItems) {
        try {
            if (!(mediaItems instanceof List) || ((List<?>) mediaItems).size() != 1) {
                return false;
            }
            Object mediaItem = ((List<?>) mediaItems).get(0);
            Object extras = getFieldValue(getFieldValue(mediaItem, "f"), "c");
            if (!(extras instanceof Bundle)
                    || !ATOMIC_CURRENT_LIST.equals(((Bundle) extras).getString(ATOMIC_LIST_KEY))) {
                return false;
            }
            Object controller = getFieldValue(getFieldValue(connection, "a"), "h");
            String mediaId = stringValue(getFieldValue(mediaItem, "a"));
            int index = 0;
            for (Object entry : atomicQueueItems(controller)) {
                if (mediaId.equals(rowMediaId(entry, index++))) {
                    invokeRequired(controller, "skipToQueueItemWithId",
                            Long.valueOf(queueItemId(entry)));
                    break;
                }
            }
            Log.w(TITLE_LOG_TAG, "vivo-browse play id=" + mediaId);
            return true;
        } catch (Throwable error) {
            Log.w(TITLE_LOG_TAG, "vivo-browse play failed", error);
            return false;
        }
    }

    private static String rowMediaId(Object queueItem, int index) {
        String id = queueMediaId(queueItem);
        return id.isEmpty() ? "vivo" + index : id;
    }

    private static Object playbackController(Object manager) {
        return manager == null ? null
                : getFieldValueQuietly(getFieldValueQuietly(manager, "a"), "h");
    }

    /**
     * getAllQueueItems stops at the upcoming-item cap (100) counted from the queue start, so a
     * long queue is extended with getQueueItems; past the cap it starts at the current item.
     */
    private static List<Object> atomicQueueItems(Object controller) {
        List<Object> items = new ArrayList<Object>();
        if (controller == null) {
            return items;
        }
        Set<Long> seen = new HashSet<Long>();
        addQueueItems(items, seen, invokeOptional(controller, "getAllQueueItems"));
        Object current = invokeOptional(controller, "getCurrentItem");
        if (current != null && !seen.contains(Long.valueOf(queueItemId(current)))) {
            items.clear();
            seen.clear();
            addQueueItems(items, seen, Collections.singletonList(current));
        }
        addQueueItems(items, seen, invokeOptional(controller, "getQueueItems"));
        return items;
    }

    private static void addQueueItems(List<Object> items, Set<Long> seen, Object source) {
        if (!(source instanceof List)) {
            return;
        }
        for (Object entry : (List<?>) source) {
            if (entry != null && seen.add(Long.valueOf(queueItemId(entry)))) {
                items.add(entry);
            }
        }
    }

    private static long queueItemId(Object queueItem) {
        return longValue(invokeOptional(queueItem, "getPlaybackQueueId"), 0L);
    }
}
