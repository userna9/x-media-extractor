package com.jesen.xextract;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ContentValues;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * X 媒体提取
 * 原理: 从链接里取出推文 ID -> 请求公开接口 api.fxtwitter.com/status/{id}
 *       -> 解析返回 JSON 里的 media 数组 -> 拿到 pbs.twimg.com / video.twimg.com 直链下载。
 * 不需要登录 X 账号。私密/已删除/年龄限制的推文提取不了。
 */
public class MainActivity extends Activity {

    private static final int BG = Color.parseColor("#0F1419");
    private static final int CARD = Color.parseColor("#1A222C");
    private static final int ACCENT = Color.parseColor("#1D9BF0");
    private static final int TEXT = Color.parseColor("#E7E9EA");
    private static final int SUB = Color.parseColor("#8B98A5");

    private EditText input;
    private TextView status;
    private LinearLayout results;
    private Button extractBtn;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private String currentId = "";
    private final List<Media> currentMedia = new ArrayList<>();
    private final Map<Long, String> pendingDownloads = new HashMap<>();
    private String lastCodecDiag = "";

    static class Media {
        String type;      // photo / video / gif
        String url;       // 直链(图片已换成原图尺寸)
        String thumb;
        int width, height;
        double duration;  // 秒
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        // 安卓 13+ 没通知权限，DownloadManager 的通知栏进度就不显示
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
        BroadcastReceiver dlReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                String name = pendingDownloads.remove(id);
                if (name == null) return;
                boolean ok = false;
                DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                if (dm != null) {
                    android.database.Cursor c = dm.query(
                            new DownloadManager.Query().setFilterById(id));
                    if (c != null && c.moveToFirst()) {
                        int st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                        ok = st == DownloadManager.STATUS_SUCCESSFUL;
                    }
                    if (c != null) c.close();
                }
                if (ok) {
                    status.setText("下载完成：下载/X提取/" + name);
                    toast("下载完成\n下载/X提取/" + name);
                } else {
                    status.setText("下载失败：" + name + "（检查网络/代理后重试）");
                    toast("下载失败：" + name);
                }
            }
        };
        IntentFilter filter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(dlReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(dlReceiver, filter);
        }
        handleIntent(getIntent());
        if (TextUtils.isEmpty(input.getText())) autoFillFromClipboard(false);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent != null && Intent.ACTION_SEND.equals(intent.getAction())) {
            String shared = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (!TextUtils.isEmpty(shared)) {
                input.setText(shared.trim());
                extract();
            }
        }
    }

    // ---------- UI ----------
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private Button makeButton(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setTextColor(primary ? Color.WHITE : TEXT);
        b.setBackground(round(primary ? ACCENT : CARD, 24));
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        return b;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(28), dp(20), dp(28));
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("𝕏 媒体提取");
        title.setTextSize(28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(TEXT);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("粘贴推特链接，提取原图 / 动图 / 视频\n也可以在 X 里点「分享」直接发到这个 App");
        sub.setTextSize(14);
        sub.setTextColor(SUB);
        sub.setPadding(0, dp(6), 0, dp(18));
        root.addView(sub);

        input = new EditText(this);
        input.setHint("https://x.com/xxx/status/1234567890");
        input.setHintTextColor(SUB);
        input.setTextColor(TEXT);
        input.setTextSize(15);
        input.setBackground(round(CARD, 16));
        input.setPadding(dp(16), dp(14), dp(16), dp(14));
        input.setMinLines(2);
        root.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(14), 0, 0);
        extractBtn = makeButton("提取", true);
        Button clear = makeButton("清空", false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(4), 0, dp(4), 0);
        row.addView(extractBtn, lp);
        row.addView(clear, lp);
        root.addView(row);

        extractBtn.setOnClickListener(v -> extract());
        clear.setOnClickListener(v -> {
            input.setText("");
            results.removeAllViews();
            currentMedia.clear();
            status.setText("");
        });

        status = new TextView(this);
        status.setTextSize(14);
        status.setTextColor(SUB);
        status.setPadding(0, dp(16), 0, dp(4));
        root.addView(status);

        results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        root.addView(results);

        TextView tip = new TextView(this);
        tip.setText("提示：下载的文件保存在「下载/X提取」文件夹。\n手机需要能正常访问 X（开着你的代理/VPN），否则接口和图片都连不上。\nX 上的动图本质是 MP4，点「保存GIF」会自动转成真 .gif 文件。");
        tip.setTextSize(12);
        tip.setTextColor(SUB);
        tip.setPadding(0, dp(20), 0, 0);
        root.addView(tip);

        setContentView(scroll);
    }

    private void autoFillFromClipboard(boolean toastIfEmpty) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null
                && cm.getPrimaryClip().getItemCount() > 0) {
            CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
            if (!TextUtils.isEmpty(t) && extractId(t.toString()) != null) {
                input.setText(t.toString().trim());
                if (toastIfEmpty) toast("已粘贴链接");
                return;
            }
        }
        if (toastIfEmpty) toast("剪贴板里没有推特链接");
    }

    // ---------- 提取 ----------
    private String extractId(String text) {
        if (text == null) return null;
        Matcher m = Pattern.compile("(?:status|statuses)/(\\d{5,25})").matcher(text);
        if (m.find()) return m.group(1);
        String trimmed = text.trim();
        if (trimmed.matches("\\d{10,25}")) return trimmed;
        return null;
    }

    private void extract() {
        final String id = extractId(input.getText().toString());
        if (id == null) {
            toast("没认出推特链接，检查一下再粘贴");
            return;
        }
        currentId = id;
        extractBtn.setEnabled(false);
        status.setText("正在提取…");
        results.removeAllViews();
        currentMedia.clear();
        new Thread(() -> {
            String error = null;
            List<Media> media = null;
            String tweetText = "";
            try {
                JSONObject root = new JSONObject(httpGet("https://api.fxtwitter.com/status/" + id));
                JSONObject tweet = root.optJSONObject("tweet");
                if (tweet == null) throw new Exception("notfound");
                tweetText = tweet.optString("text", "");
                media = parseFxMedia(tweet);
                JSONObject quote = tweet.optJSONObject("quote");
                if (quote != null) media.addAll(parseFxMedia(quote));
            } catch (Exception e1) {
                // 备用接口 vxtwitter
                try {
                    JSONObject root = new JSONObject(httpGet("https://api.vxtwitter.com/Twitter/status/" + id));
                    tweetText = root.optString("text", "");
                    media = parseVxMedia(root);
                } catch (Exception e2) {
                    error = "提取失败：推文可能已删除、是私密账号，或需要登录才能看。\n也检查一下代理/VPN 是否开着。";
                }
            }
            final List<Media> fMedia = media;
            final String fText = tweetText;
            final String fError = error;
            ui.post(() -> {
                extractBtn.setEnabled(true);
                if (fError != null) {
                    status.setText(fError);
                    return;
                }
                if (fMedia == null || fMedia.isEmpty()) {
                    status.setText("这条推文里没有图片/动图/视频。");
                    return;
                }
                currentMedia.addAll(fMedia);
                String head = "找到 " + fMedia.size() + " 个媒体";
                if (!TextUtils.isEmpty(fText)) head += "\n“" + fText + "”";
                status.setText(head);
                if (fMedia.size() > 1) {
                    Button all = makeButton("全部下载（" + fMedia.size() + " 个）", true);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp.setMargins(0, dp(10), 0, dp(4));
                    results.addView(all, lp);
                    all.setOnClickListener(v -> {
                        for (int i = 0; i < currentMedia.size(); i++) {
                            Media m = currentMedia.get(i);
                            if ("gif".equals(m.type)) saveAsGif(m, i + 1, null);
                            else download(m, i + 1, false);
                        }
                        toast("已开始下载全部，动图会自动转 GIF");
                    });
                }
                for (int i = 0; i < fMedia.size(); i++) results.addView(mediaCard(fMedia.get(i), i + 1));
            });
        }).start();
    }

    private List<Media> parseFxMedia(JSONObject tweet) {
        List<Media> out = new ArrayList<>();
        JSONObject mediaObj = tweet.optJSONObject("media");
        if (mediaObj == null) return out;
        JSONArray all = mediaObj.optJSONArray("all");
        if (all == null) return out;
        for (int i = 0; i < all.length(); i++) {
            JSONObject m = all.optJSONObject(i);
            if (m == null) continue;
            Media media = new Media();
            media.type = m.optString("type", "photo");
            media.width = m.optInt("width", 0);
            media.height = m.optInt("height", 0);
            media.duration = m.optDouble("duration", 0);
            media.thumb = m.optString("thumbnail_url", "");
            String url = m.optString("url", "");
            if ("photo".equals(media.type) || "image".equals(media.type)) {
                media.type = "photo";
                media.url = originalPhotoUrl(url);
                if (TextUtils.isEmpty(media.thumb)) media.thumb = url;
            } else {
                // video / gif: 从 formats 里挑码率最高的 mp4
                String best = url;
                long bestBitrate = -1;
                JSONArray formats = m.optJSONArray("formats");
                if (formats != null) {
                    for (int j = 0; j < formats.length(); j++) {
                        JSONObject f = formats.optJSONObject(j);
                        if (f == null) continue;
                        String fu = f.optString("url", "");
                        if (fu.contains(".mp4") && f.optLong("bitrate", 0) >= bestBitrate) {
                            bestBitrate = f.optLong("bitrate", 0);
                            best = fu;
                        }
                    }
                }
                media.url = best;
            }
            if (!TextUtils.isEmpty(media.url)) out.add(media);
        }
        return out;
    }

    private List<Media> parseVxMedia(JSONObject root) {
        List<Media> out = new ArrayList<>();
        JSONArray arr = root.optJSONArray("media_extended");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject m = arr.optJSONObject(i);
            if (m == null) continue;
            Media media = new Media();
            String t = m.optString("type", "image");
            media.type = "image".equals(t) ? "photo" : t;
            media.url = "photo".equals(media.type)
                    ? originalPhotoUrl(m.optString("url", "")) : m.optString("url", "");
            media.thumb = m.optString("thumbnail_url", media.url);
            JSONObject size = m.optJSONObject("size");
            if (size != null) {
                media.width = size.optInt("width", 0);
                media.height = size.optInt("height", 0);
            }
            media.duration = m.optLong("duration_millis", 0) / 1000.0;
            if (!TextUtils.isEmpty(media.url)) out.add(media);
        }
        return out;
    }

    /** pbs.twimg.com 的图把尺寸参数换成 name=orig 就是原图 */
    private String originalPhotoUrl(String url) {
        if (url == null) return "";
        int q = url.indexOf('?');
        String base = q >= 0 ? url.substring(0, q) : url;
        if (base.contains("pbs.twimg.com")) return base + "?name=orig";
        return url;
    }

    // ---------- 结果卡片 ----------
    private View mediaCard(Media media, int index) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(round(CARD, 16));
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.setMargins(0, dp(10), 0, 0);
        card.setLayoutParams(cardLp);

        ImageView img = new ImageView(this);
        img.setAdjustViewBounds(true);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setBackgroundColor(Color.parseColor("#000000"));
        int imgH = dp(220);
        card.addView(img, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, imgH));
        loadThumb(media.thumb, img);

        String kind = "photo".equals(media.type) ? "图片（原图）"
                : "gif".equals(media.type) ? "动图（可转 GIF）" : "视频";
        StringBuilder info = new StringBuilder();
        info.append(index).append(". ").append(kind);
        if (media.width > 0) info.append("  ").append(media.width).append("×").append(media.height);
        if (media.duration > 0) info.append(String.format(Locale.US, "  %.0f 秒", media.duration));
        TextView label = new TextView(this);
        label.setText(info.toString());
        label.setTextColor(TEXT);
        label.setTextSize(15);
        label.setPadding(0, dp(10), 0, dp(10));
        card.addView(label);

        boolean isGif = "gif".equals(media.type);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button dl = makeButton(isGif ? "保存GIF" : "下载", true);
        Button mp4 = isGif ? makeButton("存MP4", false) : null;
        Button copy = makeButton("复制直链", false);
        Button open = makeButton("打开", false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), 0, dp(3), 0);
        row.addView(dl, lp);
        if (mp4 != null) row.addView(mp4, lp);
        row.addView(copy, lp);
        row.addView(open, lp);
        card.addView(row);

        dl.setOnClickListener(v -> {
            if (isGif) saveAsGif(media, index, dl);
            else download(media, index, true);
        });
        if (mp4 != null) mp4.setOnClickListener(v -> download(media, index, true));
        copy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("x-media", media.url));
            toast("直链已复制");
        });
        open.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(media.url)));
            } catch (Exception e) {
                toast("打不开这个链接");
            }
        });
        return card;
    }

    private void loadThumb(String url, ImageView img) {
        if (TextUtils.isEmpty(url)) return;
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(15000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0");
                InputStream in = c.getInputStream();
                Bitmap bmp = BitmapFactory.decodeStream(in);
                in.close();
                if (bmp != null) ui.post(() -> img.setImageBitmap(bmp));
            } catch (Exception ignored) {
            }
        }).start();
    }

    // ---------- 下载 ----------
    private void download(Media media, int index, boolean toastIt) {
        String ext = "mp4";
        String mime = "video/mp4";
        if ("photo".equals(media.type)) {
            String path = media.url.split("\\?")[0].toLowerCase(Locale.US);
            ext = path.endsWith(".png") ? "png" : "jpg";
            mime = "png".equals(ext) ? "image/png" : "image/jpeg";
        }
        String name = "x_" + currentId + "_" + index + "." + ext;
        try {
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(media.url));
            req.setTitle(name);
            req.setDescription("X 媒体提取");
            req.setMimeType(mime);
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "X提取/" + name);
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm != null) pendingDownloads.put(dm.enqueue(req), name);
            status.setText("正在下载 " + name + " …");
            if (toastIt) toast("开始下载 " + name + "\n完成后会提示，保存在 下载/X提取");
        } catch (Exception e) {
            toast("下载启动失败：" + e.getMessage());
        }
    }

    // ---------- 动图转真 GIF ----------
    // X 的动图是 MP4：先下载到缓存，逐帧抽图，再用 GifEncoder 编成 .gif。
    // 先转到临时文件、确认真的写进了帧，才存进 下载/X提取，绝不存空壳。
    private void saveAsGif(Media media, int index, Button btn) {
        if (btn != null) btn.setEnabled(false);
        final String name = "x_" + currentId + "_" + index + ".gif";
        status.setText("正在把动图转成 GIF…");
        new Thread(() -> {
            String error = null;
            File tmp = null, tmpGif = null;
            try {
                tmp = new File(getCacheDir(), "gif_src_" + index + "_" + System.currentTimeMillis() + ".mp4");
                downloadToFile(media.url, tmp);
                if (tmp.length() == 0) throw new Exception("动图下载下来是空的");
                MediaMetadataRetriever r = new MediaMetadataRetriever();
                android.os.ParcelFileDescriptor fd = android.os.ParcelFileDescriptor.open(
                        tmp, android.os.ParcelFileDescriptor.MODE_READ_ONLY);
                r.setDataSource(fd.getFileDescriptor());
                long durMs = 0;
                String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (d != null) durMs = Long.parseLong(d);
                if (durMs <= 0 && media.duration > 0) durMs = (long) (media.duration * 1000);
                int vw = media.width, vh = media.height;
                String wStr = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                String hStr = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                if (wStr != null) vw = Integer.parseInt(wStr);
                if (hStr != null) vh = Integer.parseInt(hStr);
                String rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                if (("90".equals(rot) || "270".equals(rot)) && vw > 0 && vh > 0) {
                    int t = vw; vw = vh; vh = t;
                }
                if (vw <= 0 || vh <= 0) throw new Exception("读不到动图尺寸");
                if (durMs <= 0) durMs = 3000;
                // 宽度上限 480，帧率 12fps，最多 150 帧
                int tw = Math.min(vw, 480);
                int th = Math.max(2, (int) Math.round((double) vh * tw / vw));
                double fps = 12.0;
                int frames = (int) Math.max(2, Math.round(durMs / 1000.0 * fps));
                if (frames > 150) {
                    fps = 150000.0 / durMs;
                    frames = 150;
                }
                int delayMs = (int) Math.round(1000.0 / fps);
                tmpGif = new File(getCacheDir(), "gif_out_" + index + "_" + System.currentTimeMillis() + ".gif");
                int written = 0;
                try {
                    OutputStream out = new BufferedOutputStream(new FileOutputStream(tmpGif));
                    GifEncoder enc = new GifEncoder();
                    enc.start(out, tw, th, delayMs);
                    // 主方案：MediaCodec 逐帧解码，三条数据源轮着试
                    // （有些机型读缓存文件会找不到轨道，流式/外部目录能绕开）
                    StringBuilder diag = new StringBuilder();
                    try {
                        written = decodeWithManualParser(tmp, tw, th, fps, frames, enc);
                        diag.append("手动解析:").append(lastCodecDiag).append(" ");
                    } catch (Exception manualError) {
                        diag.append("手动解析报错:").append(manualError.getMessage()).append(" ");
                        written = 0;
                    }
                    String[] modes = {"流式", "外部目录", "缓存文件"};
                    for (int mode = 0; mode < 3 && written == 0; mode++) {
                        try {
                            written = decodeFramesWithCodec(tmp, media.url, mode, tw, th, fps, frames, enc);
                            diag.append(modes[mode]).append(":").append(lastCodecDiag).append(" ");
                        } catch (Exception codecError) {
                            diag.append(modes[mode]).append("报错:").append(codecError.getMessage()).append(" ");
                            written = 0;
                        }
                    }
                    lastCodecDiag = diag.toString().trim();
                    // 兜底：抽帧接口
                    if (written == 0) {
                        for (int i = 0; i < frames; i++) {
                            long tUs = (long) (i * 1000000.0 / fps);
                            if (tUs >= durMs * 1000L) tUs = Math.max(0, durMs * 1000L - 1000);
                            Bitmap frame = grabFrame(r, tUs, tw, th);
                            if (frame == null) continue;
                            int[] pixels = new int[tw * th];
                            frame.getPixels(pixels, 0, tw, 0, 0, tw, th);
                            frame.recycle();
                            enc.addFrame(pixels);
                            written++;
                            final int done = i + 1, total = frames;
                            ui.post(() -> status.setText("正在转 GIF… " + done + "/" + total + " 帧"));
                        }
                    }
                    enc.finish();
                    out.close();
                } finally {
                    r.release();
                    fd.close();
                }
                if (written == 0) throw new Exception("一帧都没抽出来（" + lastCodecDiag + "）");
                // 确认有内容了，再存进 下载/X提取
                OutputStream dest = openGifOutput(name);
                java.io.FileInputStream in = new java.io.FileInputStream(tmpGif);
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) dest.write(buf, 0, n);
                in.close();
                dest.close();
            } catch (Exception e) {
                error = e.getMessage() != null ? e.getMessage() : e.toString();
            } finally {
                if (tmp != null) tmp.delete();
                if (tmpGif != null) tmpGif.delete();
            }
            final String fError = error;
            ui.post(() -> {
                if (btn != null) btn.setEnabled(true);
                if (fError == null) {
                    status.setText("GIF 已保存：下载/X提取/" + name);
                    toast("GIF 保存好了\n下载/X提取/" + name);
                } else {
                    status.setText("转 GIF 失败：" + fError + "\n可以先点「存MP4」把原文件存下来。");
                }
            });
        }).start();
    }

    /**
     * 手动解析 MP4 拆出 H.264 样本，直接喂 MediaCodec。
     * 绕开系统 MediaExtractor（部分机型对正常 MP4 报 0 轨道）。
     */
    private int decodeWithManualParser(File src, int tw, int th, double fps,
                                       int maxFrames, GifEncoder enc) throws Exception {
        Mp4Parser parser = Mp4Parser.parse(src);
        MediaFormat format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, parser.width, parser.height);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(parser.csd0));
        if (parser.csd1 != null) format.setByteBuffer("csd-1", ByteBuffer.wrap(parser.csd1));
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        MediaCodec codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        codec.configure(format, null, null, 0);
        codec.start();

        int written = 0, outBuffers = 0, nullImages = 0;
        long nextTargetUs = 0;
        long frameIntervalUs = (long) (1000000.0 / fps);
        int sampleIdx = 0;
        boolean inputDone = false, outputDone = false;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long deadline = System.currentTimeMillis() + 60000;
        try {
            while (!outputDone && written < maxFrames) {
                if (System.currentTimeMillis() > deadline) break;
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        if (sampleIdx >= parser.samples.size()) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            Mp4Parser.Sample sample = parser.samples.get(sampleIdx++);
                            byte[] annexB = parser.readSampleAnnexB(sample);
                            ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                            inBuf.clear();
                            inBuf.put(annexB);
                            codec.queueInputBuffer(inIdx, 0, annexB.length, sample.ptsUs, 0);
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx >= 0) {
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (info.size > 0) outBuffers++;
                    if (info.size > 0 && info.presentationTimeUs >= nextTargetUs) {
                        Image image = codec.getOutputImage(outIdx);
                        if (image == null) nullImages++;
                        if (image != null) {
                            int[] pixels = yuvImageToRgb(image, tw, th);
                            image.close();
                            if (pixels != null) {
                                enc.addFrame(pixels);
                                written++;
                                nextTargetUs = info.presentationTimeUs + frameIntervalUs;
                                final int done = written, total = maxFrames;
                                ui.post(() -> status.setText(
                                        "正在转 GIF… " + done + "/" + total + " 帧"));
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if (eos) outputDone = true;
                }
            }
        } finally {
            try { codec.stop(); } catch (Exception ignored) {}
            codec.release();
        }
        lastCodecDiag = "样本" + parser.samples.size() + "个,解码输出" + outBuffers
                + "帧,读不到图像" + nullImages + "帧";
        return written;
    }

    /**
     * 用 MediaCodec 把 MP4 逐帧解出来，按目标帧率挑帧写进 GIF。
     * 返回写入的帧数。解码器输出 YUV，手动转 RGB 并缩放采样。
     */
    private int decodeFramesWithCodec(File src, String url, int mode, int tw, int th, double fps,
                                      int maxFrames, GifEncoder enc) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        File extCopy = null;
        if (mode == 0) {
            // 流式：直接从网络读，不落文件
            java.util.HashMap<String, String> headers = new java.util.HashMap<>();
            headers.put("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36");
            extractor.setDataSource(url, headers);
        } else if (mode == 1) {
            // 外部目录副本
            extCopy = new File(getExternalFilesDir(null), "gif_src.mp4");
            java.io.FileInputStream in = new java.io.FileInputStream(src);
            OutputStream out = new BufferedOutputStream(new FileOutputStream(extCopy));
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            out.close();
            extractor.setDataSource(extCopy.getAbsolutePath());
        } else {
            extractor.setDataSource(src.getAbsolutePath());
        }
        int track = -1;
        MediaFormat format = null;
        StringBuilder trackInfo = new StringBuilder();
        trackInfo.append("轨道").append(extractor.getTrackCount()).append("个");
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat f = extractor.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            trackInfo.append("[").append(mime).append("]");
            if (mime != null && mime.startsWith("video/")) {
                track = i;
                format = f;
                break;
            }
        }
        if (track < 0 || format == null) {
            extractor.release();
            if (extCopy != null) extCopy.delete();
            throw new Exception("找不到视频轨道(" + trackInfo + ",文件" + src.length() + "字节)");
        }
        extractor.selectTrack(track);
        String mime = format.getString(MediaFormat.KEY_MIME);
        // 关键：明确要求输出可读的 YUV420Flexible，否则很多机型给的是读不了的内部格式
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        MediaCodec codec = MediaCodec.createDecoderByType(mime);
        codec.configure(format, null, null, 0);
        codec.start();

        int written = 0;
        int outBuffers = 0, nullImages = 0;
        long nextTargetUs = 0;
        long frameIntervalUs = (long) (1000000.0 / fps);
        boolean inputDone = false, outputDone = false;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long deadline = System.currentTimeMillis() + 60000;
        try {
            while (!outputDone && written < maxFrames) {
                if (System.currentTimeMillis() > deadline) break;
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        int size = extractor.readSampleData(inBuf, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size,
                                    extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx >= 0) {
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (info.size > 0) outBuffers++;
                    if (info.size > 0 && info.presentationTimeUs >= nextTargetUs) {
                        Image image = codec.getOutputImage(outIdx);
                        if (image == null) nullImages++;
                        if (image != null) {
                            int[] pixels = yuvImageToRgb(image, tw, th);
                            image.close();
                            if (pixels != null) {
                                enc.addFrame(pixels);
                                written++;
                                nextTargetUs = info.presentationTimeUs + frameIntervalUs;
                                final int done = written, total = maxFrames;
                                ui.post(() -> status.setText(
                                        "正在转 GIF… " + done + "/" + total + " 帧"));
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if (eos) outputDone = true;
                }
            }
        } finally {
            try { codec.stop(); } catch (Exception ignored) {}
            codec.release();
            extractor.release();
            if (extCopy != null) extCopy.delete();
        }
        lastCodecDiag = "解码输出" + outBuffers + "帧,读不到图像" + nullImages + "帧";
        return written;
    }

    /** YUV_420_888 的 Image 转成 tw×th 的 ARGB 数组（最近邻采样 + BT.601） */
    private int[] yuvImageToRgb(Image image, int tw, int th) {
        try {
            int sw = image.getWidth(), sh = image.getHeight();
            Image.Plane[] planes = image.getPlanes();
            ByteBuffer yBuf = planes[0].getBuffer();
            ByteBuffer uBuf = planes[1].getBuffer();
            ByteBuffer vBuf = planes[2].getBuffer();
            int yRow = planes[0].getRowStride(), yPix = planes[0].getPixelStride();
            int uRow = planes[1].getRowStride(), uPix = planes[1].getPixelStride();
            int vRow = planes[2].getRowStride(), vPix = planes[2].getPixelStride();
            int[] pixels = new int[tw * th];
            for (int y = 0; y < th; y++) {
                int sy = Math.min(sh - 1, y * sh / th);
                for (int x = 0; x < tw; x++) {
                    int sx = Math.min(sw - 1, x * sw / tw);
                    int yv = yBuf.get(sy * yRow + sx * yPix) & 255;
                    int uvx = sx / 2, uvy = sy / 2;
                    int uv = uBuf.get(uvy * uRow + uvx * uPix) & 255;
                    int vv = vBuf.get(uvy * vRow + uvx * vPix) & 255;
                    int r = (int) (1.164 * (yv - 16) + 1.596 * (vv - 128));
                    int g = (int) (1.164 * (yv - 16) - 0.813 * (vv - 128) - 0.391 * (uv - 128));
                    int b = (int) (1.164 * (yv - 16) + 2.018 * (uv - 128));
                    r = Math.max(0, Math.min(255, r));
                    g = Math.max(0, Math.min(255, g));
                    b = Math.max(0, Math.min(255, b));
                    pixels[y * tw + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
            return pixels;
        } catch (Exception e) {
            return null;
        }
    }

    /** 多种抽帧方式轮着试：有些机型 OPTION_CLOSEST 直接返回空 */
    private Bitmap grabFrame(MediaMetadataRetriever r, long tUs, int tw, int th) {
        int[] options = {
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                MediaMetadataRetriever.OPTION_PREVIOUS_SYNC,
                MediaMetadataRetriever.OPTION_CLOSEST,
                MediaMetadataRetriever.OPTION_NEXT_SYNC,
        };
        for (int opt : options) {
            try {
                Bitmap frame = null;
                if (Build.VERSION.SDK_INT >= 27) {
                    frame = r.getScaledFrameAtTime(tUs, opt, tw, th);
                }
                if (frame == null) {
                    Bitmap raw = r.getFrameAtTime(tUs, opt);
                    if (raw != null) {
                        frame = Bitmap.createScaledBitmap(raw, tw, th, true);
                        if (frame != raw) raw.recycle();
                    }
                }
                if (frame != null) {
                    if (frame.getWidth() != tw || frame.getHeight() != th) {
                        Bitmap scaled = Bitmap.createScaledBitmap(frame, tw, th, true);
                        frame.recycle();
                        frame = scaled;
                    }
                    return frame;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private String lastDownloadDiag = "";

    private void downloadToFile(String url, File dest) throws Exception {
        // 先按 App 身份下，文件头不对就换浏览器身份+Referer 重试
        String[][] attempts = {
                {"Mozilla/5.0 (Android) XMediaExtract/1.3", null},
                {"Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36", "https://x.com/"},
        };
        Exception lastError = null;
        for (String[] attempt : attempts) {
            try {
                downloadOnce(url, dest, attempt[0], attempt[1]);
                if (looksLikeMp4(dest)) return;
                lastError = new Exception("下载到的不是 MP4（" + lastDownloadDiag + "）");
            } catch (Exception e) {
                lastError = e;
            }
        }
        throw lastError != null ? lastError : new Exception("下载失败");
    }

    private void downloadOnce(String url, File dest, String ua, String referer) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", ua);
        if (referer != null) c.setRequestProperty("Referer", referer);
        int code = c.getResponseCode();
        String type = c.getContentType();
        if (code < 200 || code >= 300) {
            lastDownloadDiag = "HTTP " + code + ", " + type;
            throw new Exception("下载被拒（" + lastDownloadDiag + "）");
        }
        InputStream in = c.getInputStream();
        OutputStream out = new BufferedOutputStream(new FileOutputStream(dest));
        byte[] buf = new byte[16384];
        int n;
        long total = 0;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            total += n;
        }
        out.close();
        in.close();
        lastDownloadDiag = "HTTP " + code + ", " + type + ", " + total + "字节, 头=" + headHex(dest);
    }

    private boolean looksLikeMp4(File f) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            byte[] head = new byte[12];
            int n = in.read(head);
            in.close();
            if (n < 12) return false;
            // MP4 第 5-8 字节是 "ftyp"
            return head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p';
        } catch (Exception e) {
            return false;
        }
    }

    private String headHex(File f) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            byte[] head = new byte[16];
            int n = in.read(head);
            in.close();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < n; i++) {
                int b = head[i] & 255;
                sb.append(b >= 32 && b < 127 ? (char) b : '.');
            }
            return sb.toString();
        } catch (Exception e) {
            return "?";
        }
    }

    private OutputStream openGifOutput(String name) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "image/gif");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/X提取");
            Uri uri = getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new Exception("创建文件失败");
            OutputStream out = getContentResolver().openOutputStream(uri);
            if (out == null) throw new Exception("打开文件失败");
            return out;
        }
        File dir = new File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "X提取");
        if (!dir.exists()) dir.mkdirs();
        return new FileOutputStream(new File(dir, name));
    }

    // ---------- 网络 ----------
    private String httpGet(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Android) XMediaExtract/1.0");
        c.setRequestProperty("Accept", "application/json");
        int code = c.getResponseCode();
        InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        if (in == null) throw new Exception("HTTP " + code);
        BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) sb.append(line);
        r.close();
        if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
        return sb.toString();
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }
}
