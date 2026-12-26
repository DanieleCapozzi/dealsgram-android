package org.telegram.dealsgram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.text.InputFilter;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.GalleryAlbums;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.EditTextCell;
import org.telegram.ui.Cells.PhotoAttachPhotoCell;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.AIEditorAlert;
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.LoadingDrawable;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.ScaleStateListAnimator;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;
import org.telegram.utils.gallery.GallerySnapshot;
import org.telegram.utils.gallery.GalleryStore;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * "Immagine AI" (AI Plus): an image for the announcement being written in a channel linked to AutoDeals.
 *
 * It starts from the text already in the message field plus what the user adds here; the image can then be changed in
 * words. "Usa nel post" hands it to Telegram's own photo editor with that text as caption, so sending and cropping stay
 * Telegram's; "Programma" schedules it with Telegram's own date picker. The server work is the mini-app's /api/announcement-image: AI Plus, the AI terms and
 * the channel's colours and logo are all handled there.
 *
 * A request keeps running when the sheet is closed: its image waits in the channel's {@link Session} and a bulletin
 * offers to open it. The latest announcement images of the AutoDeals library, also made in the mini-app or the
 * dashboard, are shown as thumbnails to use or change again.
 *
 * Up to three of the user's own photos can go with the request ("Aggiungi foto", {@link PhotoPicker}). The AI reads
 * them from the AutoDeals library, so they go there as one smaller picture, and only when an image is really asked for.
 */
public class AutoDealsImageSheet extends BottomSheet {

    /** The tab's id in Telegram's attach menu, far from its own LAYOUT_TYPE_ values. */
    public static final int ATTACH_TAB = 990;

    private static final int STATE_COMPOSE = 0;
    private static final int STATE_WORKING = 1;
    private static final int STATE_RESULT = 2;
    private static final int STATE_LOCKED = 3;

    private static final String[] FORMATS = {"1:1", "4:5", "16:9"};
    private static final float[] RATIOS = {1f, 4f / 5f, 16f / 9f};
    private static final int REQUEST_MAX = 500;
    private static final int TEXT_MAX = 8000;
    private static final int MAX_VERSIONS = 12;
    /** How the mini-app and the dashboard name announcement images; the library also has logos and format parts. */
    private static final java.util.regex.Pattern AI_IMAGE_NAME = java.util.regex.Pattern.compile("immagine-ia-\\d+\\.(jpg|png)");
    /** What the library holds, and the most a new image takes there: without that room it would be paid and not saved. */
    private static final long LIBRARY_LIMIT = 30 * 1024 * 1024;
    private static final long DETAILED_IMAGE_SIZE = 2304 * 1024;
    private static final long PLAIN_IMAGE_SIZE = 768 * 1024;
    /** Sent when the user adds no directions, as the mini-app does. */
    private static final String FROM_POST_REQUEST = "Create an image based on the announcement text. Use its main theme to choose the subject and composition.";

    /**
     * Added to the request when there are photos. The better model fails with more than one source image, so the photos
     * and the channel's logo go in one picture (see {@link #board}) and these words tell the AI what is where.
     */
    private static final String PHOTOS_REQUEST = "Attached: what to show as the main subject, recognisable, unless I ask otherwise.";
    private static final String PHOTOS_COLORS = " Its bottom strip is the channel logo: take the palette from it, do not draw it.";
    private static final String PHOTOS_LOGO = " Its bottom strip is the channel logo: place it small in one corner.";
    private static final String PHOTOS_COLORS_LOGO = " Its bottom strip is the channel logo: take the palette from it and place it small in one corner.";
    /** What the user can write, so that the words above always fit in the server's {@link #REQUEST_MAX}. */
    private static final int DIRECTIONS_MAX = 300;
    private static final int MAX_PHOTOS = 3;
    /** Longest side of the uploaded picture: enough for the AI, about 100-300 KB of the library's 30 MB. */
    private static final int PHOTO_SIDE = 1280;

    private static final Map<String, String> ERRORS = new HashMap<>();
    static {
        ERRORS.put("ai_credit_exhausted", "ImageErrorCredit");
        ERRORS.put("ai_rate_limited", "ImageErrorRate");
        ERRORS.put("invalid_request", "ImageErrorRequest");
        ERRORS.put("invalid_image", "ImageErrorOutput");
        ERRORS.put("channel_photo_missing", "ImageErrorLogo");
        ERRORS.put("ai_output_invalid", "ImageErrorOutput");
        ERRORS.put("ai_unavailable", "ImageErrorUnavailable");
        ERRORS.put("quota", "ImageErrorLibrary");
        ERRORS.put("photo_upload", "ImageErrorPhoto");
    }

    // --- Images made for a channel --------------------------------------------

    private static final class Version {
        long assetId;
        int format;
        File file;
        Bitmap thumb;
        /** Full size: kept only for the image on screen, the others are read again from their file. */
        Bitmap bitmap;
        /** What created it, to ask for another one like it; null for images from the library. */
        JSONObject request;
        boolean fromLibrary;
    }

    /** One of the user's photos, already made smaller. */
    private static final class Photo {
        File file;
        Bitmap thumb;
    }

    /** The images made for one channel since the app started, and the request on its way. */
    private static final class Session {
        final List<Version> versions = new ArrayList<>();
        Version current;
        boolean running;
        /** The request on its way changes {@link #current} instead of starting from scratch. */
        boolean editing;
        int runningFormat;
        CharSequence text;
        AutoDealsImageSheet sheet;
        /** The last answer about AI Plus was no: the next sheet opens locked at once, and asks again. */
        boolean locked;
        /** The photos to draw from: they stay while the announcement is the same, also if the sheet is closed. */
        final List<Photo> photos = new ArrayList<>();
        String photosText;
    }

    private static final Map<String, Session> sessions = new HashMap<>();

    private static Session session(int account, long dialogId) {
        String key = account + "_" + dialogId;
        Session session = sessions.get(key);
        if (session == null) {
            session = new Session();
            sessions.put(key, session);
        }
        return session;
    }

    // --- Entry points ----------------------------------------------------------

    /** Whether the attach menu offers "Immagine AI": a channel linked to AutoDeals the user can post in. */
    public static boolean isAvailable(BaseFragment fragment) {
        if (!(fragment instanceof ChatActivity)) {
            return false;
        }
        ChatActivity chat = (ChatActivity) fragment;
        return chat.getChatMode() == ChatActivity.MODE_DEFAULT && chat.autoDealsDraft == null
            && AutoDealsPublisher.isLinkedChannel(chat.getDialogId());
    }

    /** Opens the sheet on the text in the message field. */
    public static void open(BaseFragment fragment) {
        if (!(fragment instanceof ChatActivity) || fragment.getParentActivity() == null) {
            return;
        }
        ChatActivity chat = (ChatActivity) fragment;
        AndroidUtilities.hideKeyboard(fragment.getParentActivity().getCurrentFocus());
        new AutoDealsImageSheet(chat, fieldText(chat), false).show();
    }

    private static CharSequence fieldText(ChatActivity chat) {
        return chat.getChatActivityEnterView() != null ? chat.getChatActivityEnterView().getFieldText() : null;
    }

    // --- Sheet ------------------------------------------------------------------

    private final ChatActivity fragment;
    private final int account;
    private final long dialogId;
    private final long channelId;
    private final CharSequence text;
    private final Session session;

    private int state = -1;
    private int format;
    private boolean useColors;
    private boolean useLogo;
    private boolean detailed;

    private ScrollView scroll;
    private final LinearLayout composeBox;
    private final EditTextCell promptCell;
    private final View addPhotos;
    private final LinearLayout photosRow;
    private final TextView colorsChip;
    private final TextView logoChip;
    private final TextView detailedChip;
    private final LinearLayout resultBox;
    private final PictureView picture;
    private final LinearLayout waitBox;
    private final LinearLayout changeBox;
    private final EditTextBoldCursor changeField;
    private final ImageView changeSend;
    private final LinearLayout linksRow;
    private final HorizontalScrollView versionsScroll;
    private final LinearLayout versionsRow;
    private final TextView versionsTitle;
    private final View regenerateLink;
    private final TextView scheduleButton;
    private final TextView lockedText;
    private final ButtonWithCounterView button;
    private final FrameLayout bulletinContainer;

    /** A swipe down closes the sheet only from the top of the content; elsewhere it scrolls. */
    @Override
    protected boolean canDismissWithSwipe() {
        return scroll == null || !scroll.canScrollVertically(-1);
    }

    private AutoDealsImageSheet(ChatActivity fragment, CharSequence fieldText, boolean showResult) {
        super(fragment.getParentActivity(), true, fragment.getResourceProvider());
        this.fragment = fragment;
        this.account = UserConfig.selectedAccount;
        this.dialogId = fragment.getDialogId();
        this.channelId = AutoDealsPublisher.botApiChannelId(dialogId);
        this.session = session(account, dialogId);
        CharSequence trimmed = fieldText == null ? "" : AndroidUtilities.getTrimmedString(fieldText);
        this.text = TextUtils.isEmpty(trimmed) && showResult && session.text != null ? session.text : trimmed;
        session.sheet = this;
        if (!session.running && !this.text.toString().equals(session.photosText)) {
            session.photos.clear();
        }
        session.photosText = this.text.toString();

        SharedPreferences prefs = AutoDealsPublisher.prefs();
        format = Math.max(0, Math.min(FORMATS.length - 1, prefs.getInt("image_format_" + channelId, 0)));
        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
        boolean hasPhoto = chat != null && chat.photo != null && !(chat.photo instanceof TLRPC.TL_chatPhotoEmpty);
        useColors = hasPhoto && prefs.getBoolean("image_colors_" + channelId, true);
        useLogo = hasPhoto && prefs.getBoolean("image_logo_" + channelId, false);
        detailed = prefs.getBoolean("image_detailed_" + channelId, true);

        Context context = getContext();
        int gray = getThemedColor(Theme.key_windowBackgroundGray);
        int white = getThemedColor(Theme.key_windowBackgroundWhite);
        int black = getThemedColor(Theme.key_windowBackgroundWhiteBlackText);
        int hint = getThemedColor(Theme.key_windowBackgroundWhiteGrayText);
        int accent = getThemedColor(Theme.key_featuredStickers_addButton);
        setBackgroundColor(gray);
        fixNavigationBar(gray);
        behindKeyboardColorKey = Theme.key_windowBackgroundGray; // the strip under the sheet, white by default
        setApplyBottomPadding(false);

        FrameLayout root = new FrameLayout(context) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int max = AndroidUtilities.displaySize.y - AndroidUtilities.statusBarHeight - dp(56);
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(Math.min(MeasureSpec.getSize(heightMeasureSpec), max), MeasureSpec.AT_MOST));
            }
        };
        scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(0, 0, 0, dp(6 + 48 + 12 + 6));
        scroll.addView(column);
        root.addView(scroll, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        LinearLayout header = new LinearLayout(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label(DealsGramText.get("ImageTitle"), 20, black);
        title.setTypeface(AndroidUtilities.bold());
        header.addView(title, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 22, 0, 8, 0));
        ImageView close = new ImageView(context);
        close.setScaleType(ImageView.ScaleType.CENTER);
        close.setImageResource(R.drawable.ic_close_white);
        close.setColorFilter(black);
        close.setContentDescription(org.telegram.messenger.LocaleController.getString(R.string.Close));
        close.setBackground(Theme.createSelectorDrawable(Theme.multAlpha(black, .10f)));
        ScaleStateListAnimator.apply(close, .1f, 1.5f);
        close.setOnClickListener(v -> dismiss());
        header.addView(close, LayoutHelper.createLinear(48, 48, 4, 0, 8, 0));
        column.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 60));

        lockedText = label(DealsGramText.get("ImageLocked"), 15, black);
        lockedText.setPadding(dp(16), dp(14), dp(16), dp(14));
        lockedText.setBackground(Theme.createRoundRectDrawable(dp(20), white));
        column.addView(lockedText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 0, 12, 10));

        // What to draw: the announcement being written, what the user adds, and three choices.
        composeBox = new LinearLayout(context);
        composeBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout request = new LinearLayout(context);
        request.setOrientation(LinearLayout.VERTICAL);
        request.setBackground(Theme.createRoundRectDrawable(dp(20), white));
        boolean hasText = !TextUtils.isEmpty(this.text);
        if (hasText) {
            LinearLayout quote = new LinearLayout(context);
            quote.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(accent, .10f)));
            quote.setOutlineProvider(rounded(8));
            quote.setClipToOutline(true);
            View bar = new View(context);
            bar.setBackgroundColor(accent);
            quote.addView(bar, LayoutHelper.createLinear(3, LayoutHelper.MATCH_PARENT));
            LinearLayout quoted = new LinearLayout(context);
            quoted.setOrientation(LinearLayout.VERTICAL);
            quoted.setPadding(dp(9), dp(6), dp(10), dp(7));
            TextView from = label(DealsGramText.get("ImageFromPost"), 13, accent);
            from.setTypeface(AndroidUtilities.bold());
            quoted.addView(from);
            TextView body = label(null, 14, black);
            body.setMaxLines(3);
            body.setEllipsize(TextUtils.TruncateAt.END);
            setPostText(body);
            quoted.addView(body, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));
            quote.addView(quoted, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            request.addView(quote, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 12, 12, 0));
        }
        promptCell = new EditTextCell(context, DealsGramText.get(hasText ? "ImageHintPost" : "ImageHintEmpty"), true, false, -1, resourcesProvider);
        promptCell.editText.setPadding(dp(16), dp(13), dp(16), dp(15));
        promptCell.editText.setMinLines(2);
        promptCell.editText.setMaxLines(6);
        promptCell.editText.setGravity(Gravity.TOP);
        promptCell.editText.setFilters(new InputFilter[]{new InputFilter.LengthFilter(DIRECTIONS_MAX)});
        promptCell.editText.addTextChangedListener(onChange(this::updateButton));
        request.addView(promptCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        addPhotos = link(R.drawable.msg_addphoto, "ImageAddPhotos", this::pickPhotos);
        request.addView(addPhotos, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 40, 6, 0, 6, 6));
        photosRow = new LinearLayout(context);
        request.addView(photosRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 0, 8, 14));
        composeBox.addView(request, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 0, 12, 10));

        AIEditorAlert.Tabs formats = new AIEditorAlert.Tabs(context, account, false, resourcesProvider);
        formats.setPadding(dp(4), dp(4), dp(4), dp(4));
        formats.setBackground(Theme.createRoundRectDrawable(dp(28), white));
        formats.setRoundRadius(28);
        Utilities.Callback<Integer> pickFormat = index -> {
            format = index;
            formats.selectTab(index);
            prefs.edit().putInt("image_format_" + channelId, index).apply();
        };
        formats.addTab(R.drawable.dealsgram_shape_square, DealsGramText.get("ImageSquare"), pickFormat);
        formats.addTab(R.drawable.dealsgram_shape_portrait, DealsGramText.get("ImagePortrait"), pickFormat);
        formats.addTab(R.drawable.dealsgram_shape_landscape, DealsGramText.get("ImageLandscape"), pickFormat);
        formats.selectTab(format, false);
        composeBox.addView(formats, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 64, 12, 0, 12, 10));

        HorizontalScrollView chipsScroll = new HorizontalScrollView(context);
        chipsScroll.setHorizontalScrollBarEnabled(false);
        chipsScroll.setClipToPadding(false);
        chipsScroll.setPadding(dp(12), 0, dp(12), 0);
        LinearLayout chips = new LinearLayout(context);
        colorsChip = chip(R.drawable.msg_colors, "ImageColors");
        logoChip = chip(R.drawable.msg_channel, "ImageLogo");
        detailedChip = chip(R.drawable.msg_photo_settings, "ImageDetailed");
        colorsChip.setOnClickListener(v -> {
            useColors = !useColors;
            prefs.edit().putBoolean("image_colors_" + channelId, useColors).apply();
            paintChip(colorsChip, useColors);
        });
        logoChip.setOnClickListener(v -> {
            useLogo = !useLogo;
            prefs.edit().putBoolean("image_logo_" + channelId, useLogo).apply();
            paintChip(logoChip, useLogo);
        });
        detailedChip.setOnClickListener(v -> {
            detailed = !detailed;
            prefs.edit().putBoolean("image_detailed_" + channelId, detailed).apply();
            paintChip(detailedChip, detailed);
        });
        paintChip(colorsChip, useColors);
        paintChip(logoChip, useLogo);
        paintChip(detailedChip, detailed);
        if (hasPhoto) {
            chips.addView(colorsChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36, 0, 0, 8, 0));
            chips.addView(logoChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36, 0, 0, 8, 0));
        }
        chips.addView(detailedChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36));
        chipsScroll.addView(chips);
        composeBox.addView(chipsScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
        column.addView(composeBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // The post as it will look: the image over its text, on the chat's wallpaper.
        resultBox = new LinearLayout(context);
        resultBox.setOrientation(LinearLayout.VERTICAL);
        FrameLayout wall = new FrameLayout(context) {
            /** As tall as the bubble: the wallpaper's own size must not leave room under a landscape image. */
            @Override
            protected int getSuggestedMinimumHeight() {
                return 0;
            }
        };
        Drawable wallpaper = Theme.getCachedWallpaperNonBlocking();
        if (wallpaper != null) {
            wall.setBackground(wallpaper);
        } else {
            wall.setBackgroundColor(Theme.multAlpha(accent, .18f));
        }
        wall.setOutlineProvider(rounded(20));
        wall.setClipToOutline(true);
        LinearLayout bubble = new LinearLayout(context);
        bubble.setOrientation(LinearLayout.VERTICAL);
        bubble.setBackground(Theme.createRoundRectDrawable(dp(14), getThemedColor(Theme.key_chat_inBubble)));
        bubble.setOutlineProvider(rounded(14));
        bubble.setClipToOutline(true);
        picture = new PictureView(context);
        bubble.addView(picture, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        if (hasText) {
            TextView post = label(null, 15, getThemedColor(Theme.key_chat_messageTextIn));
            post.setLineSpacing(dp(2), 1f);
            post.setMaxLines(6);
            post.setEllipsize(TextUtils.TruncateAt.END);
            post.setPadding(dp(10), dp(8), dp(10), dp(10));
            setPostText(post);
            bubble.addView(post, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
        wall.addView(bubble, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 10, 10, 44, 10));
        resultBox.addView(wall, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 0, 12, 10));

        waitBox = new LinearLayout(context);
        waitBox.setOrientation(LinearLayout.VERTICAL);
        TextView working = label(DealsGramText.get("ImageWorking"), 15, black);
        working.setTypeface(AndroidUtilities.bold());
        working.setGravity(Gravity.CENTER);
        waitBox.addView(working, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        TextView wait = label(DealsGramText.get("ImageWait"), 14, hint);
        wait.setGravity(Gravity.CENTER);
        waitBox.addView(wait, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));
        resultBox.addView(waitBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24, 6, 24, 14));

        // "Cosa cambio?": changes the image in words, keeping the rest.
        changeBox = new LinearLayout(context);
        changeBox.setGravity(Gravity.CENTER_VERTICAL);
        changeBox.setBackground(Theme.createRoundRectDrawable(dp(24), white));
        changeField = new EditTextBoldCursor(context);
        changeField.setBackground(null);
        changeField.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        changeField.setTextColor(black);
        changeField.setHintTextColor(getThemedColor(Theme.key_windowBackgroundWhiteHintText));
        changeField.setHint(DealsGramText.get("ImageChangeHint"));
        changeField.setCursorColor(accent);
        changeField.setCursorSize(dp(20));
        changeField.setCursorWidth(1.5f);
        changeField.setPadding(dp(16), dp(12), dp(8), dp(12));
        changeField.setSingleLine(true);
        changeField.setImeOptions(EditorInfo.IME_ACTION_SEND);
        changeField.setFilters(new InputFilter[]{new InputFilter.LengthFilter(REQUEST_MAX)});
        changeField.setOnEditorActionListener((v, action, event) -> {
            change();
            return true;
        });
        changeBox.addView(changeField, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        changeSend = new ImageView(context);
        changeSend.setScaleType(ImageView.ScaleType.CENTER);
        changeSend.setImageResource(R.drawable.dealsgram_arrow_up);
        changeSend.setColorFilter(new PorterDuffColorFilter(getThemedColor(Theme.key_featuredStickers_buttonText), PorterDuff.Mode.SRC_IN));
        changeSend.setBackground(Theme.createRoundRectDrawable(dp(18), accent));
        changeSend.setContentDescription(DealsGramText.get("ImageChange"));
        ScaleStateListAnimator.apply(changeSend, .1f, 1.5f);
        changeSend.setOnClickListener(v -> change());
        changeBox.addView(changeSend, LayoutHelper.createLinear(36, 36, 0, 0, 6, 0));
        changeField.addTextChangedListener(onChange(this::updateChangeSend));
        resultBox.addView(changeBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 12, 0, 12, 4));

        linksRow = new LinearLayout(context);
        linksRow.setGravity(Gravity.CENTER);
        regenerateLink = link(R.drawable.msg_retry, "ImageRegenerate", this::regenerate);
        linksRow.addView(regenerateLink);
        linksRow.addView(link(R.drawable.msg_edit, "ImageNewPrompt", () -> setState(STATE_COMPOSE)));
        resultBox.addView(linksRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 0, 12, 4));
        column.addView(resultBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // The latest images, so a change that came out worse never loses the one before, and one made days ago is a tap away.
        versionsTitle = label(DealsGramText.get("ImageRecent"), 14, hint);
        column.addView(versionsTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 2, 22, 6));
        versionsScroll = new HorizontalScrollView(context);
        versionsScroll.setHorizontalScrollBarEnabled(false);
        versionsScroll.setClipToPadding(false);
        versionsScroll.setPadding(dp(12), 0, dp(12), 0);
        versionsRow = new LinearLayout(context);
        versionsScroll.addView(versionsRow);
        column.addView(versionsScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 10));

        LinearLayout buttons = new LinearLayout(context);
        buttons.setPadding(dp(12), dp(6), dp(12), dp(12));
        buttons.setBackgroundColor(gray);
        button = new ButtonWithCounterView(context, resourcesProvider).setRound();
        button.setOnClickListener(v -> onButton());
        scheduleButton = label(DealsGramText.get("Schedule"), 15, accent);
        scheduleButton.setTypeface(AndroidUtilities.bold());
        scheduleButton.setGravity(Gravity.CENTER);
        scheduleButton.setSingleLine(true);
        scheduleButton.setBackground(Theme.createRoundRectDrawable(dp(24), Theme.multAlpha(accent, .14f)));
        ScaleStateListAnimator.apply(scheduleButton, .02f, 1.5f);
        scheduleButton.setOnClickListener(v -> schedule());
        buttons.addView(scheduleButton, LayoutHelper.createLinear(0, 48, 1f, 0, 0, 8, 0));
        buttons.addView(button, LayoutHelper.createLinear(0, 48, 1.4f));
        root.addView(buttons, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));

        bulletinContainer = new FrameLayout(context);
        root.addView(bulletinContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 100, Gravity.BOTTOM, 0, 0, 0, 66));
        setCustomView(root);

        if (hasPhoto) {
            org.telegram.messenger.FileLoader.getInstance(account).loadFile(org.telegram.messenger.ImageLocation.getForChat(chat, org.telegram.messenger.ImageLocation.TYPE_BIG), chat, null, org.telegram.messenger.FileLoader.PRIORITY_NORMAL, 1);
        }
        showPhotos(0);
        updateChangeSend();
        setState(session.running ? STATE_WORKING : showResult && session.current != null ? STATE_RESULT
            : session.locked ? STATE_LOCKED : STATE_COMPOSE);
        checkAiPlus();
        loadLibrary();
    }

    /**
     * Asks whether the channel has AI Plus while the user is still writing, not after. An empty request to the image
     * action tells exactly that: the server checks AI Plus first and then rejects it as invalid, before generating,
     * spending or counting anything. Without an answer nothing changes, and creating the image tells.
     */
    private void checkAiPlus() {
        new Thread(() -> {
            boolean locked;
            try {
                JSONObject params = new JSONObject();
                params.put("channel_id", channelId);
                AutoDealsApi.getInstance(account).call("generate_announcement_image", params);
                return;
            } catch (AutoDealsApi.AutoDealsException e) {
                if (!"ai_plus_required".equals(e.code) && !"invalid_request".equals(e.code) && !"ai_acceptance_required".equals(e.code)) {
                    return;
                }
                locked = "ai_plus_required".equals(e.code);
            } catch (Exception e) {
                FileLog.e(e);
                return;
            }
            AndroidUtilities.runOnUIThread(() -> {
                session.locked = locked;
                if (locked && state == STATE_COMPOSE) {
                    AndroidUtilities.hideKeyboard(promptCell.editText);
                    setState(STATE_LOCKED);
                } else if (!locked && state == STATE_LOCKED) {
                    setState(STATE_COMPOSE);
                }
            });
        }, "dealsgram-ai-plus").start();
    }

    @Override
    public void dismiss() {
        AndroidUtilities.hideKeyboard(changeField);
        AndroidUtilities.hideKeyboard(promptCell.editText);
        if (session.sheet == this) {
            session.sheet = null;
        }
        super.dismiss();
    }

    // --- States ------------------------------------------------------------------

    private void setState(int next) {
        boolean first = state == -1;
        state = next;
        boolean result = next == STATE_WORKING || next == STATE_RESULT;
        lockedText.setVisibility(next == STATE_LOCKED ? View.VISIBLE : View.GONE);
        composeBox.setVisibility(next == STATE_COMPOSE ? View.VISIBLE : View.GONE);
        resultBox.setVisibility(result ? View.VISIBLE : View.GONE);
        waitBox.setVisibility(next == STATE_WORKING ? View.VISIBLE : View.GONE);
        changeBox.setVisibility(next == STATE_RESULT ? View.VISIBLE : View.GONE);
        linksRow.setVisibility(next == STATE_RESULT ? View.VISIBLE : View.GONE);
        scheduleButton.setVisibility(next == STATE_RESULT && fragment.canScheduleMessage() ? View.VISIBLE : View.GONE);
        regenerateLink.setVisibility(session.current != null && session.current.request != null ? View.VISIBLE : View.GONE);
        if (next == STATE_WORKING) {
            picture.wait(session.editing && session.current != null ? session.current.bitmap : null, RATIOS[session.runningFormat]);
        } else if (next == STATE_RESULT) {
            picture.show(session.current.bitmap, !first);
        }
        showVersions();
        if (!first) {
            scroll.scrollTo(0, 0);
        }
        updateButton();
    }

    private void updateButton() {
        if (button == null) {
            return;
        }
        String label;
        boolean enabled = true;
        if (state == STATE_LOCKED) {
            label = "ImageDiscover";
        } else if (state == STATE_RESULT) {
            label = "ImageUse";
        } else {
            label = "ImageCreate";
            enabled = state == STATE_WORKING || !TextUtils.isEmpty(text) || promptCell.editText.getText().toString().trim().length() > 0;
        }
        button.setText(DealsGramText.get(label), false);
        button.setEnabled(enabled);
        button.setLoading(state == STATE_WORKING);
    }

    private void updateChangeSend() {
        boolean on = changeField.getText().toString().trim().length() > 0;
        changeSend.setEnabled(on);
        changeSend.animate().alpha(on ? 1f : .35f).setDuration(150).start();
    }

    private void onButton() {
        if (state == STATE_COMPOSE) {
            createImage();
        } else if (state == STATE_RESULT) {
            use();
        } else if (state == STATE_LOCKED) {
            dismiss();
            AutoDealsPublisher.openMiniApp(fragment, "/channel/" + channelId + "/ai-plus");
        }
    }

    /** The latest images, newest first; the one in use has a ring. */
    private void showVersions() {
        boolean shown = state == STATE_COMPOSE && !session.versions.isEmpty() || state == STATE_RESULT && session.versions.size() > 1;
        versionsScroll.setVisibility(shown ? View.VISIBLE : View.GONE);
        versionsTitle.setVisibility(shown && state == STATE_COMPOSE ? View.VISIBLE : View.GONE);
        versionsRow.removeAllViews();
        for (int i = session.versions.size() - 1; i >= 0; i--) {
            Version version = session.versions.get(i);
            FrameLayout cell = new FrameLayout(getContext());
            cell.setPadding(dp(3), dp(3), dp(3), dp(3));
            if (version == session.current && state != STATE_COMPOSE) {
                cell.setBackground(ring());
            }
            ImageView thumb = new ImageView(getContext());
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.setImageBitmap(version.thumb);
            thumb.setContentDescription(DealsGramText.get("ImageRecent"));
            thumb.setOutlineProvider(rounded(11));
            thumb.setClipToOutline(true);
            cell.addView(thumb, LayoutHelper.createFrame(56, 56));
            ScaleStateListAnimator.apply(cell, .05f, 1.2f);
            cell.setOnClickListener(v -> select(version));
            versionsRow.addView(cell, LayoutHelper.createLinear(62, 62, 0, 0, 5, 0));
        }
    }

    private void select(Version version) {
        if (version.bitmap != null) {
            show(version);
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            Bitmap bitmap = BitmapFactory.decodeFile(version.file.getAbsolutePath());
            AndroidUtilities.runOnUIThread(() -> {
                if (bitmap != null && !session.running && isShowing()) {
                    version.bitmap = bitmap;
                    show(version);
                }
            });
        });
    }

    private void show(Version version) {
        makeCurrent(session, version);
        setState(STATE_RESULT);
    }

    private static void makeCurrent(Session session, Version version) {
        session.current = version;
        for (Version other : session.versions) {
            if (other != version) {
                other.bitmap = null;
            }
        }
    }

    /**
     * Adds the latest announcement images of the library to the thumbnails. The library belongs to the channel's
     * owner, so it also has the images made for their other channels. Files stay in the cache between openings.
     */
    private void loadLibrary() {
        new Thread(() -> {
            try {
                JSONArray assets = libraryAssets(account, channelId);
                if (assets == null) {
                    return;
                }
                java.util.Set<Long> known = new java.util.HashSet<>();
                List<Version> latest = new ArrayList<>();
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject asset = assets.optJSONObject(i);
                    if (asset == null) {
                        continue;
                    }
                    known.add(asset.optLong("id"));
                    if (latest.size() < MAX_VERSIONS && AI_IMAGE_NAME.matcher(asset.optString("originalName")).matches()) {
                        Version version = libraryVersion(asset);
                        if (version != null) {
                            latest.add(version);
                        }
                    }
                }
                AndroidUtilities.runOnUIThread(() -> merge(latest, known));
            } catch (Exception e) {
                FileLog.e(e);
            }
        }, "dealsgram-image-library").start();
    }

    private static JSONArray libraryAssets(int account, long channelId) throws Exception {
        JSONObject params = new JSONObject();
        params.put("channel_id", channelId);
        Object data = AutoDealsApi.getInstance(account).call("get_image_asset_library", params);
        return data instanceof JSONObject ? ((JSONObject) data).optJSONArray("assets") : null;
    }

    /** Asked right before making an image, as space may have been freed or used elsewhere meanwhile. */
    private static void checkRoom(int account, JSONObject params, int photosSize) throws AutoDealsApi.AutoDealsException {
        long needed = photosSize + ("economy".equals(params.optString("tier")) ? PLAIN_IMAGE_SIZE : DETAILED_IMAGE_SIZE);
        try {
            JSONArray assets = libraryAssets(account, params.getLong("channel_id"));
            for (int i = 0; assets != null && i < assets.length(); i++) {
                needed += assets.getJSONObject(i).optLong("sizeBytes");
            }
        } catch (Exception e) {
            // Not a reason to stop: the server checks again.
            FileLog.e(e);
            return;
        }
        if (needed > LIBRARY_LIMIT) {
            throw new AutoDealsApi.AutoDealsException("quota", null);
        }
    }

    private static Version libraryVersion(JSONObject asset) throws Exception {
        Version version = new Version();
        version.assetId = asset.optLong("id");
        version.fromLibrary = true;
        float ratio = asset.optInt("width", 1) / (float) Math.max(1, asset.optInt("height", 1));
        for (int i = 1; i < RATIOS.length; i++) {
            if (Math.abs(RATIOS[i] - ratio) < Math.abs(RATIOS[version.format] - ratio)) {
                version.format = i;
            }
        }
        version.file = cacheFile(version.assetId, asset.optString("originalName").endsWith(".png"));
        if (version.file.length() != asset.optLong("sizeBytes")) {
            byte[] bytes = AutoDealsApi.download(asset.optString("url"));
            if (bytes == null) {
                return null;
            }
            write(version.file, bytes);
        }
        version.thumb = thumb(version.file);
        return version.thumb != null ? version : null;
    }

    private void merge(List<Version> latest, java.util.Set<Long> known) {
        // Deleted meanwhile from the dashboard: changing it would fail.
        for (int i = session.versions.size() - 1; i >= 0; i--) {
            Version version = session.versions.get(i);
            if (version.fromLibrary && !known.contains(version.assetId) && version != session.current) {
                session.versions.remove(i);
            }
        }
        for (Version version : latest) {
            boolean here = false;
            for (Version other : session.versions) {
                here |= other.assetId == version.assetId;
            }
            if (!here) {
                session.versions.add(version);
            }
        }
        java.util.Collections.sort(session.versions, (a, b) -> Long.compare(a.assetId, b.assetId));
        trim(session);
        if (session.sheet == this) {
            showVersions();
        }
    }

    private static void trim(Session session) {
        for (int i = 0; session.versions.size() > MAX_VERSIONS && i < session.versions.size(); ) {
            if (session.versions.get(i) == session.current) {
                i++;
            } else {
                session.versions.remove(i);
            }
        }
    }

    private static File cacheFile(long assetId, boolean png) {
        return new File(AndroidUtilities.getCacheDir(), "dealsgram_image_" + assetId + (png ? ".png" : ".jpg"));
    }

    private static void write(File file, byte[] bytes) throws Exception {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
    }

    private static Bitmap thumb(File file) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        options.inJustDecodeBounds = false;
        options.inSampleSize = Math.max(1, Math.min(options.outWidth, options.outHeight) / dp(56));
        return BitmapFactory.decodeFile(file.getAbsolutePath(), options);
    }

    // --- Requests -----------------------------------------------------------------

    private void createImage() {
        String directions = promptCell.editText.getText().toString().trim();
        if (directions.isEmpty() && TextUtils.isEmpty(text)) {
            return;
        }
        try {
            String request = directions.isEmpty() ? FROM_POST_REQUEST : directions;
            boolean photos = !session.photos.isEmpty();
            File logo = photos && (useColors || useLogo) ? channelPhoto() : null;
            if (photos) {
                request += "\n" + PHOTOS_REQUEST + (logo == null ? "" : !useLogo ? PHOTOS_COLORS : useColors ? PHOTOS_COLORS_LOGO : PHOTOS_LOGO);
            }
            JSONObject params = params(request, format);
            params.put("use_channel_colors", useColors && !photos);
            params.put("use_logo", useLogo && !photos);
            params.put("source_asset_id", JSONObject.NULL);
            run(params, format, false, session.photos, logo);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void regenerate() {
        Version version = session.current;
        if (version != null && version.request != null) {
            try {
                // The announcement may have been rewritten since: the same directions, on what it says now.
                JSONObject again = new JSONObject(version.request.toString());
                again.put("text", params("", version.format).getString("text"));
                run(again, version.format, false, new ArrayList<>(), null);
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
    }

    /** The image to change already has its colours, its logo and its shape: only the words change it. */
    private void change() {
        String what = changeField.getText().toString().trim();
        Version source = session.current;
        if (what.isEmpty() || source == null || state != STATE_RESULT) {
            return;
        }
        try {
            JSONObject params = params(what, source.format);
            params.put("use_channel_colors", false);
            params.put("use_logo", false);
            params.put("source_asset_id", source.assetId);
            run(params, source.format, true, new ArrayList<>(), null);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private JSONObject params(String request, int shape) throws Exception {
        String post = text.toString();
        String language = DealsGramText.locale().getLanguage().toLowerCase(Locale.US);
        JSONObject params = new JSONObject();
        params.put("channel_id", channelId);
        params.put("request", request);
        params.put("text", post.length() > TEXT_MAX ? post.substring(0, TEXT_MAX) : post);
        params.put("tier", detailed ? "standard" : "economy");
        params.put("aspect_ratio", FORMATS[shape]);
        params.put("use_logo", useLogo);
        params.put("reference_asset_ids", new JSONArray());
        params.put("locale", "it".equals(language) || "de".equals(language) || "pt".equals(language) ? language : "en");
        return params;
    }

    private void run(JSONObject params, int shape, boolean editing, List<Photo> photos, File logo) {
        if (session.running) {
            return;
        }
        AndroidUtilities.hideKeyboard(changeField);
        AndroidUtilities.hideKeyboard(promptCell.editText);
        session.running = true;
        session.editing = editing;
        session.runningFormat = shape;
        session.text = text;
        setState(STATE_WORKING);
        // "Rigenera" on a changed image makes again the one it came from.
        JSONObject origin = editing ? session.current.request : params;
        request(account, dialogId, session, params, origin, shape, new ArrayList<>(photos), logo);
    }

    /** Runs without the sheet, which the user may close meanwhile. */
    private static void request(int account, long dialogId, Session session, JSONObject params, JSONObject origin, int shape, List<Photo> photos, File logo) {
        new Thread(() -> {
            Version version = null;
            String error = null;
            try {
                byte[] board = photos.isEmpty() ? null : board(photos, logo);
                checkRoom(account, params, board != null ? board.length : 0);
                if (board != null) {
                    // Also in the request kept for "Rigenera", which starts from the same picture.
                    params.put("reference_asset_ids", new JSONArray().put(upload(account, params.getLong("channel_id"), board)));
                }
                JSONObject asset = AutoDealsApi.getInstance(account).createImage(params).optJSONObject("asset");
                byte[] bytes = asset != null ? AutoDealsApi.download(asset.optString("url")) : null;
                Bitmap bitmap = bytes != null ? BitmapFactory.decodeByteArray(bytes, 0, bytes.length) : null;
                if (bitmap == null) {
                    error = "ai_output_invalid";
                } else {
                    version = new Version();
                    version.assetId = asset.optLong("id");
                    version.format = shape;
                    version.bitmap = bitmap;
                    version.request = origin;
                    version.file = cacheFile(version.assetId, bytes.length > 1 && bytes[1] == 'P');
                    write(version.file, bytes);
                    version.thumb = thumb(version.file);
                }
            } catch (AutoDealsApi.AutoDealsException e) {
                error = ERRORS.containsKey(e.code) || "ai_plus_required".equals(e.code) || "ai_acceptance_required".equals(e.code) ? e.code : e.text;
            } catch (Exception e) {
                FileLog.e(e);
                error = "ai_unavailable";
            }
            Version made = version;
            String code = error;
            AndroidUtilities.runOnUIThread(() -> finished(dialogId, session, made, code));
        }, "dealsgram-image").start();
    }

    /** Puts the photos in the library as one picture and returns its id; the same ones again give the same id. */
    private static long upload(int account, long channelId, byte[] board) throws AutoDealsApi.AutoDealsException {
        try {
            // The name must not look like an AI image: it would show up among the recent ones.
            return AutoDealsApi.getInstance(account).uploadImage(channelId, board, "foto-riferimento.jpg").getLong("id");
        } catch (Exception e) {
            FileLog.e(e);
            boolean full = e instanceof AutoDealsApi.AutoDealsException && "quota".equals(((AutoDealsApi.AutoDealsException) e).code);
            throw new AutoDealsApi.AutoDealsException(full ? "quota" : "photo_upload", null);
        }
    }

    /** The photos side by side on white and, under them, a grey strip with the channel's logo. */
    private static byte[] board(List<Photo> photos, File logo) throws AutoDealsApi.AutoDealsException {
        final int gap = 24;
        final int strip = logo != null ? 220 : 0;
        int cell = (PHOTO_SIDE - gap * (photos.size() - 1)) / photos.size();
        int maxHeight = PHOTO_SIDE - strip;
        List<Bitmap> bitmaps = new ArrayList<>();
        int height = 0;
        for (Photo photo : photos) {
            Bitmap bitmap = BitmapFactory.decodeFile(photo.file.getAbsolutePath());
            if (bitmap == null) {
                throw new AutoDealsApi.AutoDealsException("photo_upload", null);
            }
            bitmaps.add(bitmap);
            float scale = Math.min(cell / (float) bitmap.getWidth(), maxHeight / (float) bitmap.getHeight());
            height = Math.max(height, Math.round(bitmap.getHeight() * scale));
        }
        Bitmap board = Bitmap.createBitmap(PHOTO_SIDE, height + strip, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(board);
        canvas.drawColor(0xffffffff);
        android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG);
        for (int i = 0; i < bitmaps.size(); i++) {
            Bitmap bitmap = bitmaps.get(i);
            float scale = Math.min(cell / (float) bitmap.getWidth(), height / (float) bitmap.getHeight());
            float width = bitmap.getWidth() * scale;
            float tall = bitmap.getHeight() * scale;
            float left = i * (cell + gap) + (cell - width) / 2f;
            float top = (height - tall) / 2f;
            canvas.drawBitmap(bitmap, null, new android.graphics.RectF(left, top, left + width, top + tall), paint);
        }
        Bitmap avatar = logo != null ? BitmapFactory.decodeFile(logo.getAbsolutePath()) : null;
        if (avatar != null) {
            paint.setColor(0xffeeeeee);
            canvas.drawRect(0, height, PHOTO_SIDE, height + strip, paint);
            android.graphics.RectF circle = new android.graphics.RectF((PHOTO_SIDE - 200) / 2f, height + 10, (PHOTO_SIDE + 200) / 2f, height + 210);
            // Round, as Telegram shows it.
            android.graphics.BitmapShader shader = new android.graphics.BitmapShader(avatar, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP);
            android.graphics.Matrix matrix = new android.graphics.Matrix();
            matrix.setRectToRect(new android.graphics.RectF(0, 0, avatar.getWidth(), avatar.getHeight()), circle, android.graphics.Matrix.ScaleToFit.FILL);
            shader.setLocalMatrix(matrix);
            paint.setShader(shader);
            canvas.drawOval(circle, paint);
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        board.compress(Bitmap.CompressFormat.JPEG, 88, out);
        return out.toByteArray();
    }

    /** The channel's photo as Telegram keeps it on the phone: the large one when it is already there. */
    private File channelPhoto() {
        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
        if (chat == null || chat.photo == null) {
            return null;
        }
        for (TLRPC.FileLocation location : new TLRPC.FileLocation[]{chat.photo.photo_big, chat.photo.photo_small}) {
            File file = location != null ? org.telegram.messenger.FileLoader.getInstance(account).getPathToAttach(location, true) : null;
            if (file != null && file.length() > 0) {
                return file;
            }
        }
        return null;
    }

    private static void finished(long dialogId, Session session, Version version, String error) {
        session.running = false;
        AutoDealsImageSheet sheet = session.sheet;
        if (version != null) {
            session.versions.add(version);
            makeCurrent(session, version);
            trim(session);
            if (sheet != null) {
                sheet.changeField.setText("");
                sheet.setState(STATE_RESULT);
            } else {
                offerToOpen(dialogId);
            }
            return;
        }
        if (sheet == null) {
            BaseFragment last = LaunchActivity.getLastFragment();
            if (last != null && last.getParentActivity() != null) {
                BulletinFactory.of(last).createErrorBulletin(errorText(error)).setDuration(Bulletin.DURATION_PROLONG).show();
            }
            return;
        }
        if ("ai_plus_required".equals(error)) {
            session.locked = true;
            sheet.setState(STATE_LOCKED);
            return;
        }
        sheet.setState(session.editing && session.current != null ? STATE_RESULT : STATE_COMPOSE);
        BulletinFactory factory = BulletinFactory.of(sheet.bulletinContainer, sheet.resourcesProvider);
        if ("ai_acceptance_required".equals(error)) {
            factory.createSimpleBulletin(R.raw.info, DealsGramText.get("ImageAgreement"), DealsGramText.get("ImageOpen"), () -> {
                sheet.dismiss();
                AutoDealsPublisher.openMiniApp(sheet.fragment, "/channel/" + sheet.channelId + "/chat");
            }).show();
        } else {
            factory.createErrorBulletin(errorText(error)).setDuration(Bulletin.DURATION_PROLONG).show();
        }
    }

    private static String errorText(String error) {
        if ("ai_plus_required".equals(error)) {
            return DealsGramText.get("ImageLocked");
        }
        if ("ai_acceptance_required".equals(error)) {
            return DealsGramText.get("ImageAgreement");
        }
        return ERRORS.containsKey(error) ? DealsGramText.get(ERRORS.get(error)) : error;
    }

    /** The image arrived with the sheet closed: from its channel one tap opens it. */
    private static void offerToOpen(long dialogId) {
        BaseFragment last = LaunchActivity.getLastFragment();
        if (last == null || last.getParentActivity() == null) {
            return;
        }
        if (last instanceof ChatActivity && ((ChatActivity) last).getDialogId() == dialogId) {
            ChatActivity chat = (ChatActivity) last;
            BulletinFactory.of(last).createSimpleBulletin(R.raw.contact_check, DealsGramText.get("ImageReady"), DealsGramText.get("ImageOpen"), () ->
                new AutoDealsImageSheet(chat, fieldText(chat), true).show()).show();
        } else {
            BulletinFactory.of(last).createSimpleBulletin(R.raw.contact_check, DealsGramText.get("ImageReady")).show();
        }
    }

    /** Straight from here to Telegram's scheduled messages: the date picker, then the image with the announcement. */
    private void schedule() {
        Version version = session.current;
        if (version == null) {
            return;
        }
        AlertsCreator.createScheduleDatePickerDialog(getContext(), dialogId, (notify, date, repeat) -> {
            dismiss();
            session.photos.clear();
            fragment.scheduleDealsGramPhoto(media(version), TextUtils.isEmpty(text) ? null : text, notify, date, repeat);
            // Once the sheet and the picker are gone: they would take the bulletin away with them.
            AndroidUtilities.runOnUIThread(() -> {
                if (fragment.getParentActivity() != null) {
                    BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check,
                        DealsGramText.format("ImageScheduled", AutoDealsSheet.formatScheduleTime(date)), DealsGramText.get("ImageSee"),
                        fragment::openDealsGramScheduled).show();
                }
            }, 500);
        }, resourcesProvider).show();
    }

    private static SendMessagesHelper.SendingMediaInfo media(Version version) {
        SendMessagesHelper.SendingMediaInfo info = new SendMessagesHelper.SendingMediaInfo();
        info.path = version.file.getAbsolutePath();
        return info;
    }

    /** Telegram's photo editor, with the announcement as caption: it sends, and empties the field. */
    private void use() {
        Version version = session.current;
        if (version == null) {
            return;
        }
        dismiss();
        session.photos.clear();
        ArrayList<SendMessagesHelper.SendingMediaInfo> photos = new ArrayList<>();
        photos.add(media(version));
        AndroidUtilities.runOnUIThread(() -> {
            if (fragment.getParentActivity() != null) {
                fragment.openPhotosEditor(photos, TextUtils.isEmpty(text) ? null : text);
            }
        }, 150);
    }

    // --- The user's photos --------------------------------------------------------------

    private void pickPhotos() {
        AndroidUtilities.hideKeyboard(promptCell.editText);
        new PhotoPicker(fragment.getParentActivity(), MAX_PHOTOS - session.photos.size(), this::addPhotos, resourcesProvider).show();
    }

    private void addPhotos(List<MediaController.PhotoEntry> picked) {
        Utilities.globalQueue.postRunnable(() -> {
            List<Photo> ready = new ArrayList<>();
            for (MediaController.PhotoEntry entry : picked) {
                Photo photo = smaller(entry);
                if (photo != null) {
                    ready.add(photo);
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                for (Photo photo : ready) {
                    if (session.photos.size() < MAX_PHOTOS) {
                        session.photos.add(photo);
                    }
                }
                showPhotos(ready.size());
                if (ready.size() < picked.size() && isShowing()) {
                    BulletinFactory.of(bulletinContainer, resourcesProvider).createErrorBulletin(errorText("photo_upload")).setDuration(Bulletin.DURATION_PROLONG).show();
                }
            });
        });
    }

    private static Photo smaller(MediaController.PhotoEntry entry) {
        try {
            Bitmap bitmap = ImageLoader.loadBitmap(entry.path, null, PHOTO_SIDE, PHOTO_SIDE, true);
            if (bitmap == null) {
                return null;
            }
            if (bitmap.hasAlpha()) {
                // JPEG has no transparency: without this a cut-out product would get a black background.
                Bitmap opaque = Bitmap.createBitmap(bitmap.getWidth(), bitmap.getHeight(), Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(opaque);
                canvas.drawColor(0xffffffff);
                canvas.drawBitmap(bitmap, 0, 0, null);
                bitmap = opaque;
            }
            Photo photo = new Photo();
            photo.file = File.createTempFile("dealsgram_photo_", ".jpg", AndroidUtilities.getCacheDir());
            try (FileOutputStream out = new FileOutputStream(photo.file)) {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out);
            }
            photo.thumb = thumb(photo.file);
            return photo.thumb != null ? photo : null;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /** The chosen photos, each with its ✕, and a tile for another one; the last {@code added} ones pop in. */
    private void showPhotos(int added) {
        List<Photo> photos = session.photos;
        int accent = getThemedColor(Theme.key_featuredStickers_addButton);
        addPhotos.setVisibility(photos.isEmpty() ? View.VISIBLE : View.GONE);
        photosRow.setVisibility(photos.isEmpty() ? View.GONE : View.VISIBLE);
        photosRow.removeAllViews();
        for (int i = 0; i < photos.size(); i++) {
            Photo photo = photos.get(i);
            FrameLayout cell = new FrameLayout(getContext());
            ImageView thumb = new ImageView(getContext());
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.setImageBitmap(photo.thumb);
            thumb.setOutlineProvider(rounded(12));
            thumb.setClipToOutline(true);
            android.graphics.drawable.GradientDrawable border = new android.graphics.drawable.GradientDrawable();
            border.setCornerRadius(dp(12));
            border.setStroke(dp(1), getThemedColor(Theme.key_divider));
            thumb.setForeground(border);
            cell.addView(thumb, LayoutHelper.createFrame(64, 64, Gravity.LEFT | Gravity.BOTTOM));
            ImageView remove = new ImageView(getContext());
            remove.setScaleType(ImageView.ScaleType.FIT_CENTER);
            remove.setImageResource(R.drawable.ic_close_white);
            // The badge is 22 dp in a 40 dp touch area.
            remove.setPadding(dp(19), dp(6), dp(7), dp(20));
            remove.setBackground(new android.graphics.drawable.InsetDrawable(new android.graphics.drawable.LayerDrawable(new Drawable[]{
                Theme.createCircleDrawable(dp(22), getThemedColor(Theme.key_windowBackgroundWhite)),
                new android.graphics.drawable.InsetDrawable(Theme.createCircleDrawable(dp(18), 0xff5b6168), dp(2))}), dp(15), dp(2), dp(3), dp(16)));
            remove.setContentDescription(DealsGramText.get("ImageRemovePhoto"));
            remove.setOnClickListener(v -> {
                remove.setOnClickListener(null);
                cell.animate().alpha(0f).scaleX(.6f).scaleY(.6f).setDuration(140).withEndAction(() -> {
                    session.photos.remove(photo);
                    showPhotos(0);
                }).start();
            });
            cell.addView(remove, LayoutHelper.createFrame(40, 40, Gravity.RIGHT | Gravity.TOP));
            photosRow.addView(cell, LayoutHelper.createLinear(74, 72, 0, 0, 2, 0));
            if (i >= photos.size() - added) {
                cell.setScaleX(.7f);
                cell.setScaleY(.7f);
                cell.setAlpha(0f);
                cell.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT).start();
            }
        }
        if (photos.size() < MAX_PHOTOS) {
            ImageView more = new ImageView(getContext());
            more.setScaleType(ImageView.ScaleType.CENTER);
            more.setImageResource(R.drawable.msg_addphoto);
            more.setColorFilter(new PorterDuffColorFilter(accent, PorterDuff.Mode.SRC_IN));
            more.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(accent, .10f)));
            more.setContentDescription(DealsGramText.get("ImageAddPhotos"));
            ScaleStateListAnimator.apply(more, .05f, 1.2f);
            more.setOnClickListener(v -> pickPhotos());
            photosRow.addView(more, LayoutHelper.createLinear(64, 64, 0, 8, 0, 0));
        }
    }

    /** The phone's photos, newest first, to choose up to {@code max}: Telegram's gallery and cells, without its attach menu. */
    private static final class PhotoPicker extends BottomSheet {
        private final GalleryAlbums gallery = new GalleryAlbums();
        private final ArrayList<MediaController.PhotoEntry> selected = new ArrayList<>();
        private final int max;
        private final android.app.Activity activity;
        private final RecyclerListView list;
        private final androidx.recyclerview.widget.GridLayoutManager grid;
        private final TextView empty;
        private final ButtonWithCounterView button;
        private final int itemSize;
        private final NotificationCenter.NotificationCenterDelegate permission = (id, account, args) -> reload();
        private final GalleryStore.Listener listener = new GalleryStore.Listener() {
            @Override
            public void onGalleryUpdate(GallerySnapshot previous, GallerySnapshot current, Object prepared, int[] guids) {
                show(current);
            }
        };

        @Override
        protected boolean canDismissWithSwipe() {
            return list == null || !list.canScrollVertically(-1);
        }

        PhotoPicker(android.app.Activity activity, int max, Utilities.Callback<List<MediaController.PhotoEntry>> done, Theme.ResourcesProvider resourcesProvider) {
            super(activity, false, resourcesProvider);
            this.activity = activity;
            this.max = max;
            Context context = getContext();
            int gray = getThemedColor(Theme.key_windowBackgroundGray);
            int black = getThemedColor(Theme.key_windowBackgroundWhiteBlackText);
            setBackgroundColor(gray);
            fixNavigationBar(gray);
            behindKeyboardColorKey = Theme.key_windowBackgroundGray;
            setApplyBottomPadding(false);
            int gap = dp(2);
            itemSize = (Math.min(AndroidUtilities.displaySize.x, AndroidUtilities.displaySize.y) - gap) / 3 - gap;

            FrameLayout root = new FrameLayout(context) {
                @Override
                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                    int height = Math.min(MeasureSpec.getSize(heightMeasureSpec), (int) (AndroidUtilities.displaySize.y * .72f));
                    super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
                }
            };
            TextView title = new TextView(context);
            title.setText(DealsGramText.plural("ImagePick", max));
            title.setTextColor(black);
            title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
            title.setTypeface(AndroidUtilities.bold());
            title.setGravity(Gravity.CENTER_VERTICAL);
            root.addView(title, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 60, Gravity.TOP, 22, 0, 22, 0));

            list = new RecyclerListView(context, resourcesProvider);
            // As many columns as fit: three on a phone, more on a tablet or in landscape.
            grid = new androidx.recyclerview.widget.GridLayoutManager(context, 3);
            list.setLayoutManager(grid);
            list.setPadding(gap, 0, 0, dp(72));
            list.setClipToPadding(false);
            list.setOutlineProvider(rounded(16));
            list.setClipToOutline(true);
            list.setItemAnimator(null);
            list.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                int columns = Math.max(3, (r - l - gap) / (itemSize + gap));
                if (columns != grid.getSpanCount()) {
                    list.post(() -> grid.setSpanCount(columns));
                }
            });
            list.setAdapter(new RecyclerListView.SelectionAdapter() {
                @Override
                public int getItemCount() {
                    return gallery.allPhotos != null ? gallery.allPhotos.photos.size() : 0;
                }

                @Override
                public boolean isEnabled(androidx.recyclerview.widget.RecyclerView.ViewHolder holder) {
                    return true;
                }

                @Override
                public androidx.recyclerview.widget.RecyclerView.ViewHolder onCreateViewHolder(android.view.ViewGroup parent, int viewType) {
                    PhotoAttachPhotoCell cell = new PhotoAttachPhotoCell(getContext(), resourcesProvider);
                    cell.setItemSize(itemSize);
                    cell.setUnderColor(gray);
                    cell.setDelegate(PhotoPicker.this::toggle);
                    return new RecyclerListView.Holder(cell);
                }

                @Override
                public void onBindViewHolder(androidx.recyclerview.widget.RecyclerView.ViewHolder holder, int position) {
                    PhotoAttachPhotoCell cell = (PhotoAttachPhotoCell) holder.itemView;
                    MediaController.PhotoEntry entry = gallery.allPhotos.photos.get(position);
                    int index = selected.indexOf(entry);
                    cell.setPhotoEntry(entry, false, false, false, false);
                    cell.setChecked(index, index >= 0, false);
                }
            });
            list.setOnItemClickListener((view, position) -> toggle((PhotoAttachPhotoCell) view));
            root.addView(list, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP, 0, 60, 0, 0));

            empty = new TextView(context);
            empty.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText));
            empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            empty.setGravity(Gravity.CENTER);
            empty.setVisibility(View.GONE);
            root.addView(empty, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 40, 0, 40, 0));

            FrameLayout bottom = new FrameLayout(context);
            bottom.setBackgroundColor(gray);
            bottom.setPadding(dp(12), dp(6), dp(12), dp(12));
            button = new ButtonWithCounterView(context, resourcesProvider).setRound();
            button.setOnClickListener(v -> {
                if (!hasAccess()) {
                    requestAccess();
                } else if (!selected.isEmpty()) {
                    dismiss();
                    done.run(new ArrayList<>(selected));
                }
            });
            bottom.addView(button, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48));
            root.addView(bottom, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));
            setCustomView(root);

            GalleryStore.getInstance().addListener(listener);
            NotificationCenter.getGlobalInstance().addObserver(permission, NotificationCenter.activityPermissionsGranted);
            show(GalleryStore.getInstance().snapshot());
            GalleryStore.getInstance().load(0);
            if (!hasAccess()) {
                requestAccess();
            }
        }

        @Override
        public void dismiss() {
            GalleryStore.getInstance().removeListener(listener);
            NotificationCenter.getGlobalInstance().removeObserver(permission, NotificationCenter.activityPermissionsGranted);
            super.dismiss();
        }

        private void reload() {
            GalleryStore.getInstance().reload(0);
            update();
        }

        private void show(GallerySnapshot snapshot) {
            if (gallery.update(snapshot, selected::contains)) {
                list.getAdapter().notifyDataSetChanged();
            }
            update();
        }

        private void update() {
            boolean access = hasAccess();
            boolean none = gallery.isLoaded() && (gallery.allPhotos == null || gallery.allPhotos.photos.isEmpty());
            empty.setText(DealsGramText.get(access ? "ImageNoPhotos" : "ImageAllowPhotos"));
            empty.setVisibility(!access || none ? View.VISIBLE : View.GONE);
            list.setVisibility(access ? View.VISIBLE : View.GONE);
            button.setText(!access ? DealsGramText.get("ImageAllow")
                : selected.isEmpty() ? DealsGramText.get("ImageAddPhotos") : DealsGramText.plural("ImageAdd", selected.size()), false);
            button.setEnabled(!access || !selected.isEmpty());
        }

        private void toggle(PhotoAttachPhotoCell cell) {
            MediaController.PhotoEntry entry = cell.getPhotoEntry();
            if (!selected.remove(entry)) {
                if (max == 1) {
                    selected.clear();
                } else if (selected.size() >= max) {
                    AndroidUtilities.shakeViewSpring(cell, 3);
                    return;
                }
                selected.add(entry);
            }
            // The others may have lost their place in the order.
            for (int i = 0; i < list.getChildCount(); i++) {
                if (list.getChildAt(i) instanceof PhotoAttachPhotoCell) {
                    PhotoAttachPhotoCell other = (PhotoAttachPhotoCell) list.getChildAt(i);
                    int index = selected.indexOf(other.getPhotoEntry());
                    if (other.isChecked() != index >= 0) {
                        other.setChecked(index, index >= 0, true);
                    } else if (index >= 0) {
                        other.setNum(index);
                    }
                }
            }
            update();
        }

        private static String accessName() {
            return android.os.Build.VERSION.SDK_INT >= 33 ? android.Manifest.permission.READ_MEDIA_IMAGES : android.Manifest.permission.READ_EXTERNAL_STORAGE;
        }

        private boolean hasAccess() {
            return android.os.Build.VERSION.SDK_INT < 23
                || activity.checkSelfPermission(accessName()) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        }

        private void requestAccess() {
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                activity.requestPermissions(new String[]{accessName()}, org.telegram.ui.BasePermissionsActivity.REQUEST_CODE_EXTERNAL_STORAGE);
            }
        }
    }

    // --- Small views -----------------------------------------------------------------

    /** The image in the bubble: a shimmer of its shape while it is made, then the image fading in. */
    private final class PictureView extends FrameLayout {
        private final ImageView image;
        private final LoadingDrawable shimmer;
        private float ratio = 1f;
        private float shimmerAlpha;

        PictureView(Context context) {
            super(context);
            setWillNotDraw(false);
            image = new ImageView(context);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            addView(image, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            shimmer = new LoadingDrawable(resourcesProvider);
            int accent = getThemedColor(Theme.key_featuredStickers_addButton);
            shimmer.setColors(Theme.multAlpha(accent, .08f), Theme.multAlpha(accent, .24f));
            shimmer.setRadiiDp(0);
            shimmer.setAppearByGradient(false);
        }

        void wait(Bitmap changing, float nextRatio) {
            image.animate().cancel();
            image.setImageBitmap(changing);
            image.setAlpha(changing != null ? .45f : 0f);
            shimmerAlpha = 1f;
            shimmer.reset();
            setRatio(nextRatio);
            invalidate();
        }

        void show(Bitmap bitmap, boolean animated) {
            image.animate().cancel();
            image.setImageBitmap(bitmap);
            setRatio(bitmap.getWidth() / (float) Math.max(1, bitmap.getHeight()));
            if (!animated) {
                image.setAlpha(1f);
                shimmerAlpha = 0f;
                invalidate();
                return;
            }
            float from = shimmerAlpha;
            image.setAlpha(from > 0 ? 0f : .4f);
            image.animate().alpha(1f).setDuration(420).setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                .setUpdateListener(a -> {
                    shimmerAlpha = from * (1f - a.getAnimatedFraction());
                    invalidate();
                }).start();
        }

        private void setRatio(float next) {
            ratio = next;
            requestLayout();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(Math.round(width / ratio), MeasureSpec.EXACTLY));
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            if (shimmerAlpha > 0f) {
                shimmer.setBounds(0, 0, getWidth(), getHeight());
                shimmer.setAlpha((int) (255 * shimmerAlpha));
                shimmer.draw(canvas);
                invalidate();
            }
        }
    }

    private TextView label(CharSequence value, int size, int color) {
        TextView view = new TextView(getContext());
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size);
        return view;
    }

    private void setPostText(TextView view) {
        SpannableStringBuilder shown = new SpannableStringBuilder(text);
        // Animated emoji need Telegram's own message view: here their plain emoji.
        for (AnimatedEmojiSpan span : shown.getSpans(0, shown.length(), AnimatedEmojiSpan.class)) {
            shown.removeSpan(span);
        }
        view.setText(Emoji.replaceEmoji(shown, view.getPaint().getFontMetricsInt(), false));
        NotificationCenter.listenEmojiLoading(view);
    }

    private TextView chip(int icon, String key) {
        TextView chip = label(DealsGramText.get(key), 14, 0);
        chip.setTypeface(AndroidUtilities.bold());
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setPadding(dp(10), 0, dp(12), 0);
        chip.setCompoundDrawablePadding(dp(5));
        Drawable drawable = getContext().getResources().getDrawable(icon).mutate();
        drawable.setBounds(0, 0, dp(20), dp(20));
        chip.setCompoundDrawables(drawable, null, null, null);
        ScaleStateListAnimator.apply(chip, .05f, 1.2f);
        return chip;
    }

    private void paintChip(TextView chip, boolean on) {
        int accent = getThemedColor(Theme.key_featuredStickers_addButton);
        int color = on ? accent : getThemedColor(Theme.key_windowBackgroundWhiteBlackText);
        chip.setTextColor(color);
        chip.getCompoundDrawables()[0].setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
        chip.setBackground(Theme.createRoundRectDrawable(dp(18), on ? Theme.multAlpha(accent, .14f) : getThemedColor(Theme.key_windowBackgroundWhite)));
        chip.setSelected(on);
    }

    private View link(int icon, String key, Runnable action) {
        TextView link = chip(icon, key);
        int accent = getThemedColor(Theme.key_featuredStickers_addButton);
        link.setTextColor(accent);
        link.getCompoundDrawables()[0].setColorFilter(new PorterDuffColorFilter(accent, PorterDuff.Mode.SRC_IN));
        link.setOnClickListener(v -> action.run());
        link.setLayoutParams(LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 40, 2, 0, 2, 0));
        return link;
    }

    private Drawable ring() {
        android.graphics.drawable.GradientDrawable ring = new android.graphics.drawable.GradientDrawable();
        ring.setCornerRadius(dp(14));
        ring.setStroke(dp(2), getThemedColor(Theme.key_featuredStickers_addButton));
        return ring;
    }

    private static ViewOutlineProvider rounded(int radiusDp) {
        return new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(radiusDp));
            }
        };
    }

    private static android.text.TextWatcher onChange(Runnable action) {
        return new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
                action.run();
            }
        };
    }
}
