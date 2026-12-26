package org.telegram.dealsgram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.Components.ColoredImageSpan;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.ScaleStateListAnimator;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Clicks on the AZDeals short links of a post, shown to the channel's owner next to the views and, from the
 * message menu, in a sheet. The post itself has the links, so no AutoDeals post has to be looked up.
 * Clicks belong to the link: two posts with the same one show the same number.
 */
public final class AutoDealsClicks {

    private static final Pattern SHORT_LINK = Pattern.compile("^https?://azdeals\\.link/([A-Za-z0-9_-]{8})(?:[/?#].*)?$");
    private static final int DAYS = 7;
    private static final int DAY = 24 * 60 * 60;
    private static final long REFRESH_MS = 60 * 1000L;
    /** A channel that is not in AutoDeals: no point in asking again at every message. */
    private static final long RETRY_MS = 10 * 60 * 1000L;
    /** The posts that appear together are asked together. */
    private static final int BATCH_DELAY_MS = 250;
    /** As many links as the server takes in one request. */
    private static final int BATCH = 100;
    private static final AutoDealsApi.Origin ORIGIN = new AutoDealsApi.Origin("post_clicks", "channel");

    /** The clicks of one link: all of them and those of seven UTC days, from day {@link #first} since 1970. */
    private static final class Link {
        int clicks;
        int first;
        final int[] days = new int[DAYS];
        long loadedAt;
        /** False when AZDeals does not count this link in this channel. */
        boolean known;

        int on(int day) {
            return day >= first && day < first + DAYS ? days[day - first] : 0;
        }
    }

    private static final class Channel {
        final Map<String, Link> links = new HashMap<>();
        final Set<String> wanted = new LinkedHashSet<>();
        boolean loading;
        long nextLoad;
        /** Found among the user's AutoDeals channels: not checked again at every batch. */
        volatile boolean linked;
    }

    // Main thread only.
    private static final Map<Long, Channel> channels = new HashMap<>();
    private static final Set<ChatMessageCell> cells = Collections.newSetFromMap(new WeakHashMap<>());

    private AutoDealsClicks() {
    }

    // --- On the message ------------------------------------------------------

    /** The time of a message with the clicks of its links before it; the same text when there are none. */
    public static CharSequence withClicks(ChatMessageCell cell, MessageObject message, CharSequence time) {
        if (!isOwnPost(message)) {
            return time;
        }
        cells.add(cell);
        want(message);
        int clicks = count(message);
        if (clicks <= 0) {
            return time;
        }
        // The first space makes the gap after the views as wide as the one before the time.
        SpannableStringBuilder text = new SpannableStringBuilder(" c");
        ColoredImageSpan icon = new ColoredImageSpan(R.drawable.dealsgram_click);
        icon.setSize((int) (Theme.chat_timePaint.getTextSize() - dp(1)));
        text.setSpan(icon, 1, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return text.append(' ').append(LocaleController.formatShortNumber(clicks, null)).append("  ").append(time);
    }

    /** Clicks of the post's links; -1 when the post has none that AZDeals counts, or they are not known yet. */
    public static int count(MessageObject message) {
        Channel channel = isOwnPost(message) ? channels.get(key(message.currentAccount, message.getDialogId())) : null;
        int total = -1;
        for (String code : channel != null ? codes(message) : Collections.<String>emptySet()) {
            Link link = channel.links.get(code);
            if (link != null && link.known) {
                total = Math.max(total, 0) + link.clicks;
            }
        }
        return total;
    }

    /** Statistics are only for the owner, as on the server. */
    private static boolean isOwnPost(MessageObject message) {
        if (message == null || message.getId() <= 0 || message.scheduled || message.getDialogId() >= 0) {
            return false;
        }
        TLRPC.Chat chat = MessagesController.getInstance(message.currentAccount).getChat(-message.getDialogId());
        return chat != null && chat.creator && chat.broadcast;
    }

    private static Set<String> codes(MessageObject message) {
        Set<String> codes = new LinkedHashSet<>();
        for (String link : AutoDealsPublisher.messageLinks(message)) {
            Matcher matcher = SHORT_LINK.matcher(link);
            if (matcher.matches()) {
                codes.add(matcher.group(1));
            }
        }
        return codes;
    }

    private static long key(int account, long dialogId) {
        return dialogId * 10 - account;
    }

    // --- Data ----------------------------------------------------------------

    /** Asks for the clicks of the post's links that are missing or older than a minute. */
    private static void want(MessageObject message) {
        long key = key(message.currentAccount, message.getDialogId());
        Channel channel = channels.get(key);
        if (channel == null) {
            channels.put(key, channel = new Channel());
        }
        long now = SystemClock.elapsedRealtime();
        for (String code : codes(message)) {
            Link link = channel.links.get(code);
            if (link == null || now - link.loadedAt > REFRESH_MS) {
                channel.wanted.add(code);
            }
        }
        load(message.currentAccount, message.getDialogId(), channel);
    }

    private static void load(int account, long dialogId, Channel channel) {
        if (channel.loading || channel.wanted.isEmpty() || SystemClock.elapsedRealtime() < channel.nextLoad) {
            return;
        }
        channel.loading = true;
        AndroidUtilities.runOnUIThread(() -> {
            List<String> all = new ArrayList<>(channel.wanted);
            // The latest wanted are the ones on screen.
            List<String> codes = new ArrayList<>(all.subList(Math.max(0, all.size() - BATCH), all.size()));
            new Thread(() -> {
                long channelId = AutoDealsPublisher.botApiChannelId(dialogId);
                Map<String, Link> loaded = null;
                boolean linked = true;
                try {
                    channel.linked = linked = channel.linked || isLinked(account, channelId);
                    loaded = linked ? read(account, channelId, codes, today() - DAYS + 1) : null;
                } catch (Exception e) {
                    FileLog.e(e);
                }
                Map<String, Link> links = loaded;
                long wait = links != null ? 0 : linked ? REFRESH_MS : RETRY_MS;
                AndroidUtilities.runOnUIThread(() -> {
                    channel.loading = false;
                    channel.nextLoad = SystemClock.elapsedRealtime() + wait;
                    if (links == null) {
                        channel.wanted.clear();
                        return;
                    }
                    channel.wanted.removeAll(codes);
                    if (store(channel, links)) {
                        refreshMessages(dialogId);
                    }
                    load(account, dialogId, channel);
                });
            }, "dealsgram-clicks").start();
        }, BATCH_DELAY_MS);
    }

    /** Whether a number shown on the messages changed. */
    private static boolean store(Channel channel, Map<String, Link> links) {
        boolean changed = false;
        for (Map.Entry<String, Link> entry : links.entrySet()) {
            Link before = channel.links.put(entry.getKey(), entry.getValue());
            changed |= entry.getValue().clicks != (before != null ? before.clicks : 0);
        }
        return changed;
    }

    private static boolean isLinked(int account, long channelId) throws Exception {
        for (JSONObject own : AutoDealsPublisher.loadChannels(account)) {
            if (own.optLong("id") == channelId) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Link> read(int account, long channelId, List<String> codes, int first) throws Exception {
        JSONObject params = new JSONObject();
        params.put("channel_id", channelId);
        params.put("codes", new JSONArray(codes));
        params.put("from", utc("yyyy-MM-dd", Locale.US).format(date(first)));
        JSONArray items = ((JSONObject) AutoDealsApi.getInstance(account).call("get_azdeals_click_stats", params, ORIGIN)).getJSONArray("links");
        Map<String, Link> links = new HashMap<>();
        for (String code : codes) {
            Link link = new Link();
            link.first = first;
            link.loadedAt = SystemClock.elapsedRealtime();
            links.put(code, link);
        }
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            Link link = links.get(item.getString("code"));
            if (link != null) {
                link.known = true;
                link.clicks = item.getInt("clicks");
                for (int day = 0; day < DAYS; day++) {
                    link.days[day] = item.getJSONArray("days").getInt(day);
                }
            }
        }
        return links;
    }

    /** Days since 1970 in UTC, as AZDeals counts them. */
    private static int today() {
        return (int) (System.currentTimeMillis() / 1000 / DAY);
    }

    private static Date date(int day) {
        return new Date(day * (long) DAY * 1000);
    }

    private static SimpleDateFormat utc(String pattern, Locale locale) {
        SimpleDateFormat format = new SimpleDateFormat(pattern, locale);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format;
    }

    private static void refreshMessages(long dialogId) {
        for (ChatMessageCell cell : new ArrayList<>(cells)) {
            MessageObject message = cell != null ? cell.getMessageObject() : null;
            if (message != null && message.getDialogId() == dialogId && cell.isAttachedToWindow() && count(message) >= 0) {
                cell.forceResetMessageObject();
                cell.requestLayout();
                cell.invalidate();
            }
        }
    }

    // --- Sheet ---------------------------------------------------------------

    public static void show(BaseFragment fragment, MessageObject message) {
        if (fragment == null || fragment.getParentActivity() == null || count(message) < 0) {
            return;
        }
        new Sheet(fragment, message).show();
    }

    private static final class Sheet extends BottomSheet {

        private final MessageObject message;
        private final Channel channel;
        private final Map<String, String> titles = new LinkedHashMap<>();
        private final LinearLayout content;
        private final Bars bars;

        Sheet(BaseFragment fragment, MessageObject message) {
            super(fragment.getParentActivity(), false, fragment.getResourceProvider());
            this.message = message;
            channel = channels.get(key(message.currentAccount, message.getDialogId()));
            Map<String, String> names = AutoDealsPublisher.linkTitles(message);
            for (String link : AutoDealsPublisher.messageLinks(message)) {
                Matcher matcher = SHORT_LINK.matcher(link);
                if (matcher.matches() && channel.links.get(matcher.group(1)) != null && channel.links.get(matcher.group(1)).known) {
                    String name = names.get(link);
                    if (!TextUtils.isEmpty(name) || !titles.containsKey(matcher.group(1))) {
                        titles.put(matcher.group(1), TextUtils.isEmpty(name) ? "azdeals.link/" + matcher.group(1) : name);
                    }
                }
            }
            Context context = getContext();
            int gray = getThemedColor(Theme.key_windowBackgroundGray);
            setBackgroundColor(gray);
            fixNavigationBar(gray);
            behindKeyboardColorKey = Theme.key_windowBackgroundGray; // the strip under the sheet, white by default

            LinearLayout column = new LinearLayout(context);
            column.setOrientation(LinearLayout.VERTICAL);
            column.setPadding(0, 0, 0, dp(12));

            FrameLayout header = new FrameLayout(context);
            header.addView(text(DealsGramText.get("ClicksTitle"), 20, true, Theme.key_windowBackgroundWhiteBlackText),
                LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.CENTER_VERTICAL, 22, 0, 60, 0));
            ImageView close = new ImageView(context);
            close.setScaleType(ImageView.ScaleType.CENTER);
            close.setImageResource(R.drawable.ic_close_white);
            close.setColorFilter(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
            close.setBackground(Theme.createSelectorDrawable(Theme.multAlpha(getThemedColor(Theme.key_windowBackgroundWhiteBlackText), .10f)));
            close.setContentDescription(LocaleController.getString(R.string.Close));
            ScaleStateListAnimator.apply(close, .1f, 1.5f);
            close.setOnClickListener(v -> dismiss());
            header.addView(close, LayoutHelper.createFrame(48, 48, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 8, 0));
            column.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 60));

            content = new LinearLayout(context);
            content.setOrientation(LinearLayout.VERTICAL);
            column.addView(content);
            int first = message.messageOwner.date / DAY;
            bars = new Bars(context, first);
            fill();
            setCustomView(column);

            // The numbers of the messages open the sheet at once; the days of an older post are only read here.
            if (first > today() - DAYS) {
                bars.set(channel.links);
            } else {
                loadDays(first);
            }
        }

        private void loadDays(int first) {
            List<String> codes = new ArrayList<>(titles.keySet());
            int account = message.currentAccount;
            long channelId = AutoDealsPublisher.botApiChannelId(message.getDialogId());
            new Thread(() -> {
                try {
                    Map<String, Link> links = read(account, channelId, codes.subList(0, Math.min(BATCH, codes.size())), first);
                    AndroidUtilities.runOnUIThread(() -> bars.set(links));
                } catch (Exception e) {
                    // The bars stay without numbers.
                    FileLog.e(e);
                }
            }, "dealsgram-clicks").start();
        }

        private void fill() {
            Context context = getContext();
            int views = message.messageOwner.views;
            int total = 0;
            int today = 0;
            for (String code : titles.keySet()) {
                total += channel.links.get(code).clicks;
                today += channel.links.get(code).on(today());
            }

            LinearLayout numbers = card(context, LinearLayout.HORIZONTAL);
            number(numbers, String.valueOf(total), DealsGramText.get("ClicksTotal"));
            number(numbers, String.valueOf(today), DealsGramText.get("ClicksToday"));
            // The same link can be in more posts, or be opened from outside Telegram: over 100% it means nothing.
            if (views > 0 && total <= views) {
                number(numbers, Math.round(total * 100f / views) + "%",
                    DealsGramText.format("ClicksOfViews", LocaleController.formatShortNumber(views, null)));
            }
            content.addView(numbers, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 0, 12, 10));

            LinearLayout week = card(context, LinearLayout.VERTICAL);
            week.addView(text(DealsGramText.get("ClicksWeek"), 14, false, Theme.key_windowBackgroundWhiteGrayText));
            week.addView(bars, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 132, 0, 10, 0, 0));
            content.addView(week, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 0, 12, 10));

            if (titles.size() > 1) {
                LinearLayout list = card(context, LinearLayout.VERTICAL);
                List<String> sorted = new ArrayList<>(titles.keySet());
                Collections.sort(sorted, (a, b) -> channel.links.get(b).clicks - channel.links.get(a).clicks);
                for (String code : sorted) {
                    LinearLayout row = new LinearLayout(context);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    TextView name = text(titles.get(code), 15, false, Theme.key_windowBackgroundWhiteBlackText);
                    name.setMaxLines(1);
                    name.setEllipsize(TextUtils.TruncateAt.END);
                    row.addView(name, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 12, 0));
                    row.addView(text(String.valueOf(channel.links.get(code).clicks), 15, true, Theme.key_windowBackgroundWhiteBlackText));
                    list.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 40));
                }
                content.addView(list, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 0, 12, 0));
            }
        }

        private LinearLayout card(Context context, int orientation) {
            LinearLayout card = new LinearLayout(context);
            card.setOrientation(orientation);
            card.setPadding(dp(16), dp(14), dp(16), dp(14));
            card.setBackground(Theme.createRoundRectDrawable(dp(20), getThemedColor(Theme.key_windowBackgroundWhite)));
            return card;
        }

        private void number(LinearLayout numbers, String value, String label) {
            LinearLayout cell = new LinearLayout(numbers.getContext());
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.addView(text(value, 24, true, Theme.key_windowBackgroundWhiteBlackText));
            cell.addView(text(label, 13, false, Theme.key_windowBackgroundWhiteGrayText));
            numbers.addView(cell, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));
        }

        private TextView text(String value, int size, boolean bold, int color) {
            TextView view = new TextView(getContext());
            view.setText(value);
            view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size);
            view.setTypeface(bold ? AndroidUtilities.bold() : null);
            view.setTextColor(getThemedColor(color));
            return view;
        }

        /** One bar a day with its clicks above, from the post's day; a day without clicks keeps a thin line. */
        private final class Bars extends View {

            private final int[] days = new int[DAYS];
            private final int first;
            private int max = 1;
            private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final TextPaint value = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            private final TextPaint label = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            private final RectF rect = new RectF();
            private final String[] names = new String[DAYS];

            Bars(Context context, int first) {
                super(context);
                this.first = first;
                value.setTextSize(dp(13));
                value.setTypeface(AndroidUtilities.bold());
                value.setTextAlign(Paint.Align.CENTER);
                value.setColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
                label.setTextSize(dp(12));
                label.setTextAlign(Paint.Align.CENTER);
                label.setColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText));
                SimpleDateFormat format = utc("EEE", DealsGramText.locale());
                for (int i = 0; i < DAYS; i++) {
                    names[i] = format.format(date(first + i));
                }
            }

            void set(Map<String, Link> links) {
                max = 1;
                for (int i = 0; i < DAYS; i++) {
                    days[i] = 0;
                    for (String code : titles.keySet()) {
                        Link link = links.get(code);
                        days[i] += link != null ? link.on(first + i) : 0;
                    }
                    max = Math.max(max, days[i]);
                }
                invalidate();
            }

            @Override
            protected void onDraw(Canvas canvas) {
                float slot = getWidth() / (float) DAYS;
                float bottom = getHeight() - dp(22);
                float space = bottom - dp(20);
                int accent = getThemedColor(Theme.key_featuredStickers_addButton);
                int today = today();
                for (int i = 0; i < DAYS; i++) {
                    float center = slot * (i + .5f);
                    if (first + i <= today) { // days still to come have only their name
                        float height = days[i] > 0 ? Math.max(dp(8), space * days[i] / max) : dp(3);
                        rect.set(center - dp(13), bottom - height, center + dp(13), bottom);
                        bar.setColor(days[i] > 0 ? accent : Theme.multAlpha(accent, .2f));
                        float radius = Math.min(dp(6), height / 2);
                        canvas.drawRoundRect(rect, radius, radius, bar);
                        if (days[i] > 0) {
                            canvas.drawText(String.valueOf(days[i]), center, bottom - height - dp(6), value);
                        }
                    }
                    canvas.drawText(names[i], center, getHeight() - dp(4), label);
                }
            }
        }
    }
}
