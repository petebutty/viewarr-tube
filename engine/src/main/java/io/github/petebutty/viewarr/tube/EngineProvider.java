package io.github.petebutty.viewarr.tube;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Intent;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import androidx.tvprovider.media.tv.Channel;
import androidx.tvprovider.media.tv.PreviewProgram;
import androidx.tvprovider.media.tv.TvContractCompat;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.liskovsoft.mediaserviceinterfaces.ContentService;
import com.liskovsoft.mediaserviceinterfaces.MediaItemService;
import com.liskovsoft.mediaserviceinterfaces.ServiceManager;
import com.liskovsoft.mediaserviceinterfaces.SignInService;
import com.liskovsoft.mediaserviceinterfaces.data.ChapterItem;
import com.liskovsoft.mediaserviceinterfaces.data.MediaFormat;
import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItem;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItemFormatInfo;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItemMetadata;
import com.liskovsoft.mediaserviceinterfaces.data.MediaSubtitle;
import com.liskovsoft.mediaserviceinterfaces.data.SponsorSegment;
import com.liskovsoft.mediaserviceinterfaces.oauth.Account;
import com.liskovsoft.sharedutils.prefs.GlobalPreferences;
import com.liskovsoft.youtubeapi.service.YouTubeServiceManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.TimeUnit;

import io.reactivex.disposables.Disposable;
import io.reactivex.schedulers.Schedulers;

/**
 * Viewarr Tube's only door: Viewarr and Previewarr ask for something by name ({@link #call}) and get JSON back; they
 * draw and play everything themselves. Behind it is SmartTube's engine, untouched, which does the talking to YouTube
 * (sign-in included), so a fix there is a rebuild here.
 * <p>
 * Only apps signed with this app's own key are answered ({@link #checkCaller}).
 * <p>
 * Methods (the answer is under "json", a failure under "error"):
 * <ul>
 * <li>status: signed in or not, the accounts (name and picture only)</li>
 * <li>signin_start, signin_state, signin_cancel, signout, account (arg: its id)</li>
 * <li>home, subscriptions, history, recommended, playlists, trending: rows of cards</li>
 * <li>channel (arg: channel id), open (arg: a card's ref: its playlist or channel), more (arg: a row's id: its next
 * cards)</li>
 * <li>search (arg: the words), suggest (arg: what's typed so far)</li>
 * <li>video (arg: video id): what the player needs; details (arg: video id): title, description, chapters, up next</li>
 * <li>position (arg: video id, extras: seconds), sponsor (arg: video id), subscribe / unsubscribe (arg: channel id)</li>
 * </ul>
 * A long video's stream list can be big, so "video" gives a link (content://…/mpd/&lt;id&gt;) the player opens itself.
 */
public class EngineProvider extends ContentProvider {
    private static final String TAG = "ViewarrTube";
    public static final String AUTHORITY = "io.github.petebutty.viewarr.tube";
    /** What the app on the other side can rely on; raised when an answer changes shape. */
    private static final int API = 1;
    /** Previewarr's YouTube card intent (its launcher app): a video plays in its player, or its YouTube page opens. */
    private static final String YOUTUBE_ACTION = "io.github.petebutty.viewarr.YOUTUBE";
    private static final String PREVIEWARR_PACKAGE = "io.github.petebutty.viewarr.launcher";
    /** Cards per TV home screen row, and the prefix that marks our own channels (Previewarr lists them by name). */
    private static final int TV_CARDS = 12;
    private static final String TV_PREFIX = "tube:";
    private static final String SIGN_IN_URL = "https://yt.be/activate";
    private static final int MAX_CLIENT_TRIES = 11;

    /** Rows handed out, by the id given with them: "more" and "open" need the engine's own object back. */
    private static final Map<Integer, MediaGroup> sGroups = Collections.synchronizedMap(new LinkedHashMap<Integer, MediaGroup>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, MediaGroup> eldest) {
            return size() > 400;
        }
    });
    private static int sNextGroup = 1;

    private static Disposable sSignIn;
    private static volatile String sSignInState = "idle";
    private static volatile String sSignInCode;
    private static volatile String sSignInError;

    private static boolean sReady;

    @Override
    public boolean onCreate() {
        return true;
    }

    private synchronized void ready() {
        if (!sReady) {
            // The engine keeps its sign-in and settings here.
            GlobalPreferences.instance(getContext());
            sReady = true;
        }
    }

    /** Only this app itself and apps signed with the same key (Viewarr, Previewarr); a test build also answers adb. */
    private void checkCaller() {
        int uid = Binder.getCallingUid();
        if (uid == Process.myUid()) {
            return;
        }
        Context context = getContext();
        if (context != null && context.getPackageManager().checkSignatures(uid, Process.myUid()) == PackageManager.SIGNATURE_MATCH) {
            return;
        }
        if (BuildConfig.DEBUG && (uid == Process.ROOT_UID || uid == Process.SHELL_UID)) {
            return;
        }
        throw new SecurityException("Viewarr Tube only answers Viewarr and Previewarr");
    }

    @Nullable
    @Override
    public Bundle call(@NonNull String method, @Nullable String arg, @Nullable Bundle extras) {
        checkCaller();
        ready();
        Bundle out = new Bundle();
        long token = Binder.clearCallingIdentity();
        try {
            out.putString("json", String.valueOf(run(method, arg, extras)));
        } catch (Throwable e) {
            Log.w(TAG, method + " failed", e);
            out.putString("error", e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : ""));
        } finally {
            Binder.restoreCallingIdentity(token);
        }
        return out;
    }

    private Object run(String method, String arg, Bundle extras) throws Exception {
        ServiceManager service = YouTubeServiceManager.instance();
        ContentService content = service.getContentService();
        MediaItemService media = service.getMediaItemService();
        switch (method) {
            case "status":
                return status(service.getSignInService());
            case "signin_start":
                return signInStart(service.getSignInService());
            case "signin_state":
                return signInState();
            case "signin_cancel":
                stopSignIn();
                sSignInState = "idle";
                return signInState();
            case "signout": {
                SignInService signIn = service.getSignInService();
                Account account = signIn.getSelectedAccount();
                if (account != null) {
                    signIn.removeAccount(account);
                }
                service.invalidateCache();
                return status(signIn);
            }
            case "account": {
                SignInService signIn = service.getSignInService();
                for (Account account : nonNull(signIn.getAccounts())) {
                    if (String.valueOf(account.getId()).equals(arg)) {
                        signIn.selectAccount(account);
                        service.invalidateCache();
                    }
                }
                return status(signIn);
            }
            case "home":
                return groups(content.getHome());
            case "subscriptions":
                return groups(one(content.getSubscriptions()));
            case "history":
                return groups(one(content.getHistory()));
            case "recommended":
                return groups(one(content.getRecommended()));
            case "channels":
                return groups(one(content.getSubscribedChannelsByNewContent()));
            case "playlists":
                return groups(content.getPlaylistsObserve().toList().blockingGet());
            case "trending":
                return groups(flat(content.getTrendingObserve().toList().blockingGet()));
            case "channel":
                return groups(flat(content.getChannelObserve(arg).toList().blockingGet()));
            case "open": {
                MediaItem item = item(arg);
                return groups(item == null ? null : one(content.getGroup(item)));
            }
            case "more": {
                MediaGroup group = sGroups.get(parse(arg));
                return groups(group == null ? null : one(content.continueGroup(group)));
            }
            case "search":
                return groups(content.getSearch(arg));
            // Channels only (the Channels tab's quick search): the search's channel cards, in their groups.
            case "publish_channels":
                return publishChannels(content);
            case "search_channels":
                return groups(content.getSearch(arg), true);
            case "suggest":
                return new JSONArray(nonNull(content.getSearchTags(arg)));
            case "video":
                return video(playable(service, media, arg), arg);
            case "details":
                return details(media.getMetadata(arg));
            case "position":
                media.updateHistoryPosition(arg, extras != null ? extras.getFloat("seconds", 0f) : 0f);
                return new JSONObject().put("ok", true);
            case "comments":
                // A video's comments ([arg] = details' comments_key), or the next page or a comment's replies
                // ([arg] = a "next" or "replies" key from an earlier answer).
                return comments(service, arg);
            case "sponsor":
                // Every kind SponsorBlock has (the library's default asks for sponsors only): the app picks what to skip.
                return sponsor(media.getSponsorSegments(arg, SPONSOR_KINDS));
            case "subscribe":
                media.subscribe(arg);
                return new JSONObject().put("ok", true);
            case "unsubscribe":
                media.unsubscribe(arg);
                return new JSONObject().put("ok", true);
            default:
                throw new IllegalArgumentException("No such method: " + method);
        }
    }

    // Sign-in: YouTube's TV way. A code to type at yt.be/activate on a phone; the engine waits for it to be used.

    private JSONObject status(SignInService signIn) throws JSONException {
        JSONArray accounts = new JSONArray();
        for (Account account : nonNull(signIn.getAccounts())) {
            if (account == null || account.isEmpty()) {
                continue;
            }
            accounts.put(new JSONObject()
                    .put("id", account.getId())
                    .put("name", account.getName())
                    .put("picture", account.getAvatarImageUrl())
                    .put("selected", account.isSelected()));
        }
        return new JSONObject()
                .put("api", API)
                .put("version", BuildConfig.VERSION_NAME)
                .put("signed_in", signIn.isSigned())
                .put("accounts", accounts);
    }

    private JSONObject signInStart(SignInService signIn) throws Exception {
        stopSignIn();
        sSignInCode = null;
        sSignInError = null;
        sSignInState = "starting";
        final CountDownLatch first = new CountDownLatch(1);
        sSignIn = signIn.signInObserve()
                .subscribeOn(Schedulers.io())
                .subscribe(code -> {
                    sSignInCode = code;
                    sSignInState = "waiting";
                    first.countDown();
                }, error -> {
                    sSignInError = error.getMessage();
                    sSignInState = "error";
                    first.countDown();
                }, () -> {
                    sSignInState = "done";
                    YouTubeServiceManager.instance().invalidateCache();
                    first.countDown();
                });
        first.await(20, TimeUnit.SECONDS);
        return signInState();
    }

    private JSONObject signInState() throws JSONException {
        return new JSONObject()
                .put("state", sSignInState)
                .put("code", sSignInCode)
                .put("url", SIGN_IN_URL)
                .put("error", sSignInError);
    }

    private static void stopSignIn() {
        Disposable running = sSignIn;
        sSignIn = null;
        if (running != null && !running.isDisposed()) {
            running.dispose();
        }
    }

    // Rows and cards

    private JSONArray groups(List<MediaGroup> list) throws JSONException {
        return groups(list, false);
    }

    private JSONArray groups(List<MediaGroup> list, boolean channelsOnly) throws JSONException {
        JSONArray out = new JSONArray();
        for (MediaGroup group : nonNull(list)) {
            if (group == null || group.getMediaItems() == null || group.getMediaItems().isEmpty()) {
                continue;
            }
            int id;
            synchronized (sGroups) {
                id = sNextGroup++;
                sGroups.put(id, group);
            }
            JSONArray items = new JSONArray();
            List<MediaItem> cards = group.getMediaItems();
            for (int i = 0; i < cards.size(); i++) {
                MediaItem card = cards.get(i);
                if (card != null && (!channelsOnly || "channel".equals(kindOf(card)))) {
                    items.put(card(card, id + ":" + i));
                }
            }
            if (items.length() == 0) {
                continue;
            }
            out.put(new JSONObject()
                    .put("id", id)
                    .put("title", group.getTitle())
                    .put("type", group.getType())
                    .put("channel_id", group.getChannelId())
                    .put("more", group.getNextPageKey() != null)
                    .put("items", items));
        }
        return out;
    }

    private static String kindOf(MediaItem item) {
        switch (item.getType()) {
            case MediaItem.TYPE_CHANNEL:
                return "channel";
            case MediaItem.TYPE_PLAYLIST:
                return "playlist";
            default:
                return item.getVideoId() != null ? "video" : item.getPlaylistId() != null ? "playlist" : item.getChannelId() != null ? "channel" : "other";
        }
    }

    private static JSONObject card(MediaItem item, String ref) throws JSONException {
        String kind = kindOf(item);
        CharSequence second = item.getSecondTitle();
        return new JSONObject()
                .put("ref", ref)
                .put("kind", kind)
                .put("video_id", item.getVideoId())
                .put("channel_id", item.getChannelId())
                .put("playlist_id", item.getPlaylistId())
                .put("title", item.getTitle())
                .put("subtitle", second != null ? second.toString() : null)
                .put("author", item.getAuthor())
                .put("thumb", item.getCardImageUrl())
                .put("backdrop", item.getBackgroundImageUrl())
                .put("duration_ms", item.getDurationMs())
                .put("badge", item.getBadgeText())
                .put("live", item.isLive())
                .put("upcoming", item.isUpcoming())
                .put("shorts", item.isShorts())
                .put("watched", item.getPercentWatched())
                .put("new", item.hasNewContent());
    }

    /** The engine's card behind a ref ("row id:place in the row"). */
    private static MediaItem item(String ref) {
        if (ref == null) {
            return null;
        }
        String[] parts = ref.split(":");
        if (parts.length != 2) {
            return null;
        }
        MediaGroup group = sGroups.get(parse(parts[0]));
        int at = parse(parts[1]);
        List<MediaItem> cards = group != null ? group.getMediaItems() : null;
        return cards != null && at >= 0 && at < cards.size() ? cards.get(at) : null;
    }

    // A video

    /**
     * What YouTube gives for a video depends on which of its own apps the engine says it is. Some are only given
     * streams in a form made for YouTube's own players; Viewarr's player needs the open kind (DASH, or HLS for live).
     * So the engine's next identity is tried, a few at most, until one gives those. The engine remembers the one that
     * worked, so this is paid once, not for every video.
     */
    private static final Pattern TEXT_SET = Pattern.compile("<AdaptationSet\\b([^>]*mimeType=\"text/vtt\"[^>]*)>(.*?)</AdaptationSet>\\s*", Pattern.DOTALL);
    private static final Pattern LANG_ATTR = Pattern.compile("\\slang=\"([^\"]*)\"");
    private static final Pattern URL_LANG = Pattern.compile("[?&;]lang=([A-Za-z0-9_-]+)");
    private static final Pattern BASE_URL = Pattern.compile("<BaseURL>([^<]*)</BaseURL>");

    /**
     * The stream list's subtitles made fit for a player's menu. YouTube's machine translations (a track for every
     * language it knows, 150 or so a video) are left out, as is a second copy of the same track; each one kept gets
     * its language code, with its name as a label (the list had the name where the code goes).
     */
    static String tidySubtitles(String mpd) {
        Matcher sets = TEXT_SET.matcher(mpd);
        StringBuffer out = new StringBuffer(mpd.length());
        List<String> seen = new ArrayList<>();
        while (sets.find()) {
            String attrs = sets.group(1);
            String body = sets.group(2);
            Matcher url = BASE_URL.matcher(body);
            String link = url.find() ? url.group(1) : null;
            String kept = "";
            if (link != null && !link.contains("tlang=") && !seen.contains(link)) {
                seen.add(link);
                Matcher name = LANG_ATTR.matcher(attrs);
                Matcher code = URL_LANG.matcher(link);
                if (name.find() && code.find()) {
                    String label = name.group(1).replaceAll("\\*+$", "").trim();
                    kept = "<AdaptationSet" + attrs.substring(0, name.start()) + " lang=\"" + code.group(1) + "\"" + attrs.substring(name.end()) + ">"
                            + "\n      <Label>" + label + "</Label>" + body + "</AdaptationSet>\n    ";
                } else {
                    kept = sets.group();
                }
            }
            sets.appendReplacement(out, Matcher.quoteReplacement(kept));
        }
        sets.appendTail(out);
        return out.toString();
    }

    /**
     * Before a video is looked up: the library is told it has already tried (and failed) to fetch YouTube's list of
     * translation languages. With that list it made a subtitle track per language for every video, which cost about
     * three seconds a video on a TV box and filled the player's menu. Done from outside (its fields aren't public) so
     * the library's own code stays as it comes; if those fields ever change, this does nothing and videos just start
     * slower.
     */
    private static void fewerSubtitles() {
        try {
            Object info = com.liskovsoft.youtubeapi.videoinfo.V2.VideoInfoService.instance();
            java.lang.reflect.Field tries = info.getClass().getDeclaredField("mTranslationLanguagesAttempts");
            tries.setAccessible(true);
            tries.setInt(info, 99);
            java.lang.reflect.Field list = info.getClass().getDeclaredField("mCachedTranslationLanguages");
            list.setAccessible(true);
            list.set(info, null);
        } catch (Throwable e) {
            Log.w(TAG, "fewerSubtitles: " + e);
        }
    }

    private static MediaItemFormatInfo playable(ServiceManager service, MediaItemService media, String videoId) {
        fewerSubtitles();
        MediaItemFormatInfo info = media.getFormatInfo(videoId);
        MediaItemFormatInfo first = info;
        for (int tries = 0; tries < MAX_CLIENT_TRIES && !opens(info); tries++) {
            service.switchNextClientNow();
            service.invalidateFormatCache();
            info = media.getFormatInfo(videoId);
        }
        return opens(info) ? info : first;
    }

    private static boolean opens(MediaItemFormatInfo info) {
        return info != null && !info.isUnplayable() && (info.containsDashFormats() || info.containsHlsUrl() || info.containsDashUrl());
    }

    private JSONObject video(MediaItemFormatInfo info, String videoId) throws Exception {
        if (info == null) {
            throw new IllegalStateException("YouTube gave nothing for this video");
        }
        JSONObject out = new JSONObject()
                .put("video_id", videoId)
                .put("title", info.getTitle())
                .put("author", info.getAuthor())
                .put("channel_id", info.getChannelId())
                .put("seconds", info.getLengthSeconds())
                .put("live", info.isLive())
                .put("unplayable", info.isUnplayable())
                .put("reason", info.getPlayabilityReason())
                .put("has_dash", info.containsDashFormats())
                .put("has_sabr", info.containsSabrFormats())
                .put("hls", info.getHlsManifestUrl())
                .put("dash", info.getDashManifestUrl())
                .put("expires", info.getStreamsExpireTimeMs());
        MediaItemFormatInfo.ClientInfo client = info.getClientInfo();
        if (client != null) {
            out.put("user_agent", client.getUserAgent()).put("client", client.getClientName());
        }
        // The streams as a list the player understands, written beside the cache and opened by link.
        if (info.containsDashFormats()) {
            InputStream mpd = info.createMpdStream();
            if (mpd != null) {
                File file = mpdFile(videoId);
                ByteArrayOutputStream all = new ByteArrayOutputStream();
                try {
                    byte[] buffer = new byte[16 * 1024];
                    int read;
                    while ((read = mpd.read(buffer)) > 0) {
                        all.write(buffer, 0, read);
                    }
                } finally {
                    mpd.close();
                }
                try (OutputStream to = new FileOutputStream(file)) {
                    to.write(tidySubtitles(all.toString("UTF-8")).getBytes("UTF-8"));
                }
                out.put("mpd", "content://" + AUTHORITY + "/mpd/" + file.getName());
            }
        }
        if (info.containsUrlFormats()) {
            out.put("urls", new JSONArray(nonNull(info.createUrlList())));
        }
        JSONArray formats = new JSONArray();
        for (MediaFormat format : nonNull(info.getAdaptiveFormats())) {
            if (format != null) {
                formats.put(new JSONObject()
                        .put("itag", format.getITag())
                        .put("mime", format.getMimeType())
                        .put("width", format.getWidth())
                        .put("height", format.getHeight())
                        .put("fps", format.getFps())
                        .put("bitrate", format.getBitrate())
                        .put("label", format.getQualityLabel())
                        .put("language", format.getLanguage())
                        .put("kind", format.getFormatType()));
            }
        }
        out.put("formats", formats);
        JSONArray subtitles = new JSONArray();
        for (MediaSubtitle subtitle : nonNull(info.getSubtitles())) {
            if (subtitle != null) {
                subtitles.put(new JSONObject()
                        .put("url", subtitle.getBaseUrl())
                        .put("language", subtitle.getLanguageCode())
                        .put("name", subtitle.getName())
                        .put("mime", subtitle.getMimeType())
                        .put("codecs", subtitle.getCodecs()));
            }
        }
        out.put("subtitles", subtitles);
        return out;
    }

    /** One page of comments: each one's author, picture, words, when, likes, and its replies' key; then the next page's key. */
    private JSONObject comments(ServiceManager service, String key) throws JSONException {
        JSONArray list = new JSONArray();
        String next = null;
        if (key != null && !key.isEmpty()) {
            com.liskovsoft.mediaserviceinterfaces.data.CommentGroup group = null;
            try {
                group = service.getCommentsService().getCommentsObserve(key).blockingFirst(null);
            } catch (RuntimeException e) {
                // (Nothing there, or comments turned off for this video: an empty list.)
            }
            if (group != null) {
                for (com.liskovsoft.mediaserviceinterfaces.data.CommentItem c : nonNull(group.getComments())) {
                    if (c == null || c.isEmpty()) {
                        continue;
                    }
                    list.put(new JSONObject()
                            .put("id", c.getId())
                            .put("author", c.getAuthorName())
                            .put("picture", c.getAuthorPhoto())
                            .put("text", c.getMessage())
                            .put("published", c.getPublishedDate())
                            .put("likes", c.getLikeCount())
                            .put("reply_count", c.getReplyCount())
                            .put("replies", c.getNestedCommentsKey()));
                }
                next = group.getNextCommentsKey();
            }
        }
        return new JSONObject().put("comments", list).put("next", next);
    }

    private JSONObject details(MediaItemMetadata meta) throws JSONException {
        if (meta == null) {
            throw new IllegalStateException("YouTube gave nothing for this video");
        }
        CharSequence second = meta.getSecondTitle();
        JSONArray chapters = new JSONArray();
        for (ChapterItem chapter : nonNull(meta.getChapters())) {
            if (chapter != null) {
                chapters.put(new JSONObject()
                        .put("title", chapter.getTitle())
                        .put("start_ms", chapter.getStartTimeMs())
                        .put("thumb", chapter.getCardImageUrl()));
            }
        }
        // (Up next and the suggestion rows are cards like any others: they can be opened and continued.)
        JSONArray suggestions = groups(meta.getSuggestions());
        JSONObject out = new JSONObject()
                .put("video_id", meta.getVideoId())
                .put("title", meta.getTitle())
                .put("subtitle", second != null ? second.toString() : null)
                .put("description", meta.getDescription())
                .put("author", meta.getAuthor())
                .put("author_picture", meta.getAuthorImageUrl())
                .put("channel_id", meta.getChannelId())
                .put("views", meta.getViewCount())
                .put("likes", meta.getLikeCount())
                .put("published", meta.getPublishedDate())
                .put("subscribers", meta.getSubscriberCount())
                .put("subscribed", meta.isSubscribed())
                .put("like_status", meta.getLikeStatus())
                .put("live", meta.isLive())
                .put("upcoming", meta.isUpcoming())
                .put("duration_ms", meta.getDurationMs())
                .put("watched", meta.getPercentWatched())
                .put("chapters", chapters)
                .put("comments_key", meta.getCommentsKey())
                .put("suggestions", suggestions);
        MediaItem next = meta.getNextVideo();
        if (next != null) {
            out.put("next", card(next, null));
        }
        return out;
    }

    private static final java.util.Set<String> SPONSOR_KINDS = new java.util.HashSet<>(java.util.Arrays.asList(
            SponsorSegment.CATEGORY_SPONSOR, SponsorSegment.CATEGORY_SELF_PROMO, SponsorSegment.CATEGORY_INTERACTION,
            SponsorSegment.CATEGORY_INTRO, SponsorSegment.CATEGORY_OUTRO, SponsorSegment.CATEGORY_PREVIEW_RECAP,
            SponsorSegment.CATEGORY_FILLER, SponsorSegment.CATEGORY_MUSIC_OFF_TOPIC, SponsorSegment.CATEGORY_POI_HIGHLIGHT));

    private static JSONArray sponsor(List<SponsorSegment> segments) throws JSONException {
        JSONArray out = new JSONArray();
        for (SponsorSegment segment : nonNull(segments)) {
            if (segment != null) {
                out.put(new JSONObject()
                        .put("start_ms", segment.getStartMs())
                        .put("end_ms", segment.getEndMs())
                        .put("category", segment.getCategory())
                        .put("action", segment.getAction()));
            }
        }
        return out;
    }

    private File mpdFile(String videoId) {
        File dir = new File(getContext().getCacheDir(), "mpd");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        // (Old ones go as new ones come: a video's list is only good for a few hours anyway.)
        File[] old = dir.listFiles();
        if (old != null && old.length > 30) {
            for (File file : old) {
                if (System.currentTimeMillis() - file.lastModified() > 6 * 3600_000L) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
        }
        return new File(dir, String.valueOf(videoId).replaceAll("[^A-Za-z0-9_-]", "_") + ".mpd");
    }

    @Nullable
    @Override
    public ParcelFileDescriptor openFile(@NonNull Uri uri, @NonNull String mode) throws FileNotFoundException {
        checkCaller();
        List<String> path = uri.getPathSegments();
        if (path.size() != 2 || !"mpd".equals(path.get(0)) || !path.get(1).matches("[A-Za-z0-9_-]+\\.mpd")) {
            throw new FileNotFoundException(String.valueOf(uri));
        }
        File file = new File(new File(getContext().getCacheDir(), "mpd"), path.get(1));
        if (!file.isFile()) {
            throw new FileNotFoundException(String.valueOf(uri));
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Nullable
    @Override
    public String getType(@NonNull Uri uri) {
        return "application/dash+xml";
    }

    // Small helpers

    private static int parse(String number) {
        try {
            return Integer.parseInt(number);
        } catch (NumberFormatException | NullPointerException e) {
            return -1;
        }
    }

    /** The films' cards of [groups] that are videos (their ids), flattened in order. */
    private static List<MediaItem> itemsOf(List<MediaGroup> groups) {
        List<MediaItem> out = new ArrayList<>();
        for (MediaGroup group : nonNull(groups)) {
            if (group != null && group.getMediaItems() != null) {
                out.addAll(group.getMediaItems());
            }
        }
        return out;
    }

    /** The intent a card on a TV home screen row opens: Previewarr's YouTube page (on [tab]), or a video in its player. */
    private static String openUri(String videoId, String title, int tab) {
        Intent intent = new Intent(YOUTUBE_ACTION).setPackage(PREVIEWARR_PACKAGE).putExtra("tab", tab);
        if (videoId != null) {
            intent.putExtra("video", videoId).putExtra("title", title);
        }
        return intent.toUri(Intent.URI_INTENT_SCHEME);
    }

    /**
     * The YouTube rows for the TV home screen (Previewarr's "Allow app channels" lists them, switched on one by one):
     * Home, Subscriptions, History and Playlists, each as a channel of up to [TV_CARDS] cards, rewritten each time.
     * Previewarr asks for this when its home screen is up.
     */
    private JSONObject publishChannels(ContentService content) throws Exception {
        Context context = getContext();
        ContentResolver cr = context.getContentResolver();
        JSONObject out = new JSONObject();
        int channels = 0;
        int cards = 0;
        // (Key, name shown, the cards, the page's tab to open for a card that isn't a video.)
        Object[][] rows = {
            {"home", "Home", itemsOf(content.getHome()), 0},
            {"subscriptions", "Subscriptions", itemsOf(one(content.getSubscriptions())), 1},
            {"history", "History", itemsOf(one(content.getHistory())), 3},
            {"playlists", "Playlists", itemsOf(content.getPlaylistsObserve().toList().blockingGet()), 4},
        };
        for (Object[] row : rows) {
            String key = (String) row[0];
            String name = (String) row[1];
            @SuppressWarnings("unchecked") List<MediaItem> items = (List<MediaItem>) row[2];
            int tab = (Integer) row[3];
            long channelId = tvChannel(cr, context, key, name, tab);
            if (channelId < 0) {
                continue;
            }
            channels++;
            // The channel's old cards go; the new ones come in.
            // (Asked for without a "where": Android refuses one on its TV listings from an ordinary app ("Selection not
            // allowed"), which stopped every row after the first being made, and any card at all. An app only ever sees
            // its own cards there, so they're picked out by channel here.)
            try (Cursor old = cr.query(TvContractCompat.PreviewPrograms.CONTENT_URI,
                    new String[]{TvContractCompat.PreviewPrograms._ID, TvContractCompat.PreviewPrograms.COLUMN_CHANNEL_ID}, null, null, null)) {
                while (old != null && old.moveToNext()) {
                    if (old.getLong(1) == channelId) {
                        cr.delete(TvContractCompat.buildPreviewProgramUri(old.getLong(0)), null, null);
                    }
                }
            }
            int weight = TV_CARDS;
            int shown = 0;
            for (MediaItem item : items) {
                if (shown >= TV_CARDS) {
                    break;
                }
                String videoId = item.getVideoId();
                if (item.getTitle() == null || (videoId == null && item.getPlaylistId() == null && item.getChannelId() == null)) {
                    continue;
                }
                String thumb = item.getCardImageUrl();
                PreviewProgram.Builder program = new PreviewProgram.Builder()
                        .setChannelId(channelId)
                        .setType(TvContractCompat.PreviewPrograms.TYPE_CLIP)
                        .setTitle(item.getTitle())
                        .setInternalProviderId(videoId != null ? videoId : item.getPlaylistId() != null ? item.getPlaylistId() : item.getChannelId())
                        .setIntentUri(Uri.parse(openUri(videoId, item.getTitle(), tab)))
                        .setWeight(weight--);
                if (thumb != null) {
                    program.setPosterArtUri(Uri.parse(thumb)).setPosterArtAspectRatio(TvContractCompat.PreviewPrograms.ASPECT_RATIO_16_9);
                }
                if (cr.insert(TvContractCompat.PreviewPrograms.CONTENT_URI, program.build().toContentValues()) != null) {
                    cards++;
                    shown++;
                }
            }
        }
        return out.put("channels", channels).put("cards", cards);
    }

    /** The TV channel for [key], made if it isn't there yet (its id), or -1. */
    private long tvChannel(ContentResolver cr, Context context, String key, String name, int tab) {
        String internal = TV_PREFIX + key;
        try (Cursor cur = cr.query(TvContractCompat.Channels.CONTENT_URI,
                new String[]{TvContractCompat.Channels._ID, TvContractCompat.Channels.COLUMN_INTERNAL_PROVIDER_ID}, null, null, null)) {
            while (cur != null && cur.moveToNext()) {
                if (internal.equals(cur.getString(1))) {
                    return cur.getLong(0);
                }
            }
        }
        try {
            Channel channel = new Channel.Builder()
                    .setType(TvContractCompat.Channels.TYPE_PREVIEW)
                    .setDisplayName(name)
                    .setInternalProviderId(internal)
                    .setAppLinkIntentUri(Uri.parse(openUri(null, null, tab)))
                    .build();
            long id = ContentUris.parseId(cr.insert(TvContractCompat.Channels.CONTENT_URI, channel.toContentValues()));
            // (Asks the launcher to show it, as Previewarr does for its own rows.)
            TvContractCompat.requestChannelBrowsable(context, id);
            return id;
        } catch (Exception e) {
            Log.w(TAG, "tv channel " + key + ": " + e);
            return -1;
        }
    }

    private static <T> List<T> nonNull(List<T> list) {
        return list != null ? list : Collections.<T>emptyList();
    }

    private static List<MediaGroup> one(MediaGroup group) {
        return group != null ? Collections.singletonList(group) : Collections.<MediaGroup>emptyList();
    }

    private static List<MediaGroup> flat(List<List<MediaGroup>> lists) {
        List<MediaGroup> out = new ArrayList<>();
        for (List<MediaGroup> list : nonNull(lists)) {
            out.addAll(nonNull(list));
        }
        return out;
    }

    // Nothing here is a table: only call() and openFile() are used.

    @Nullable
    @Override
    public Cursor query(@NonNull Uri uri, @Nullable String[] projection, @Nullable String selection, @Nullable String[] selectionArgs, @Nullable String sortOrder) {
        return null;
    }

    @Nullable
    @Override
    public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) {
        return null;
    }

    @Override
    public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(@NonNull Uri uri, @Nullable ContentValues values, @Nullable String selection, @Nullable String[] selectionArgs) {
        return 0;
    }
}
