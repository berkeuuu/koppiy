package com.ekrankopya.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.SharedPreferences;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.ekrankopya.app.BarcodeRunner.Found;
import com.ekrankopya.app.BarcodeRunner.Rec;
import com.ekrankopya.app.BarcodeRunner.Snapshot;

/**
 * Seri barkod modu: normal barkod modunun hızlı kardeşi. Normal mod (BarcodeRunner) hiç değişmedi.
 *
 * Farklar:
 *  - Barkod ekranı açılınca kendiliğinden üstte küçük bir "Seri ekle" düğmesi çıkar; tek basış yeter,
 *    ayrıca "eklensin mi?" diye sormaz (basmak onaydır).
 *  - Sabit beklemeler yerine ekranı sık sık yoklar: değişiklik olur olmaz bir sonraki adıma geçer.
 *  - "Barkod tarandı" yazısının kaybolmasını beklemek yerine uygulamanın gönderdiği olayları sayar.
 *    Bu cihazda olayların geldiği bir kez kanıtlanınca hızlı yola geçer; kanıtlanmazsa eski güvenli
 *    yoldan (yazı kaybolana kadar bekle) devam eder.
 *  - Hatasızlık: her barkod yazıldıktan sonra alandan geri okunur, Ekle'den hemen önce bir kez daha
 *    kontrol edilir; aynı barkod iki kez eklenmez; "bulunamadı / zaten / hatalı" gibi bir uyarı
 *    görülürse hemen durur; başarı görülmezse durur ve kaçıncıda kaldığını söyler.
 *  - Uyarıları (donuk çantası gibi) yine ASLA kendisi onaylamaz.
 */
final class SerialBarcodeRunner {

    private static final Locale TR = new Locale("tr", "TR");
    private static final String OK_TEXT = "barkod tarandı";
    private static final String[] BAD_WORDS = {
            "bulunamad", "geçersiz", "hatalı", "hata ", "hata:", "zaten", "eşleşm", "ait değil", "başarısız"
    };

    private static String lower(CharSequence s) {
        return s == null ? "" : s.toString().toLowerCase(TR);
    }

    private static final class Cancel extends RuntimeException {
    }

    private static final class Fail extends RuntimeException {
        Fail(String m) {
            super(m);
        }
    }

    private final AccessibilityService svc;
    private final WindowManager wm;
    private final SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private volatile boolean cancelled;
    private volatile boolean running;
    private Thread worker;

    /** Ortadaki durum/soru penceresi (sadece ana iş parçacığında dokunulur). */
    private View panel;
    private TextView statusText;
    /** Üstteki "Seri ekle" teklif düğmesi. */
    private View offer;
    private TextView offerText;

    // Olaylardan gelen işaretler (ana iş parçacığı yazar, çalışan okur)
    private volatile String pkg;
    private final AtomicInteger okEvents = new AtomicInteger();
    private volatile String badEvent;
    // Hızlı doğrulama yolları: ikisi de çalışma sırasında kanıtlanmadan kullanılmaz.
    /** Her Ekle'ye tam bir "Barkod tarandı" olayı geldiği art arda iki kez görüldü mü? */
    private boolean eventsWork;
    private int eventStreak;
    private boolean eventsBroken;
    private int evStart;
    /** Eklenen barkodun kartında "okutuldu" işareti beliriyor mu? */
    private int cardOk;
    private boolean cardBroken;
    /** Ekle'den sonra uygulama yazma alanını boşaltıyor mu? null = henüz bilinmiyor. */
    private Boolean clearsField;

    // Teklif düğmesi için
    private boolean checkPending;
    private String handledKey;

    SerialBarcodeRunner(AccessibilityService svc, WindowManager wm) {
        this.svc = svc;
        this.wm = wm;
        this.prefs = Prefs.get(svc);
    }

    boolean isRunning() {
        return running;
    }

    private Palette pal() {
        return Palette.of(svc);
    }

    // ------------------------------------------------------------------ olaylar

    /** CopyService her olayı buraya iletir (ana iş parçacığı). */
    void onEvent(AccessibilityEvent ev) {
        if (ev == null) {
            return;
        }
        CharSequence p = ev.getPackageName();
        String evPkg = p == null ? null : p.toString();
        if (evPkg == null || evPkg.equals(svc.getPackageName())) {
            return;
        }
        if (running) {
            if (pkg != null && pkg.equals(evPkg)) {
                StringBuilder sb = new StringBuilder();
                List<CharSequence> texts = ev.getText();
                if (texts != null) {
                    for (CharSequence t : texts) {
                        if (t != null) {
                            sb.append(t).append(' ');
                        }
                    }
                }
                if (ev.getContentDescription() != null) {
                    sb.append(ev.getContentDescription());
                }
                String l = lower(sb);
                int type = ev.getEventType();
                // Sadece "bir mesaj göründü" anlamına gelen olaylar sayılır (görünüş başına bir kez gelir).
                boolean showEvent = type == AccessibilityEvent.TYPE_ANNOUNCEMENT
                        || type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
                        || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
                if (l.contains(OK_TEXT)) {
                    if (showEvent) {
                        okEvents.incrementAndGet();
                    }
                } else if (looksBad(l)) {
                    badEvent = sb.toString().trim();
                }
            }
            return;
        }
        int type = ev.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            scheduleCheck();
        }
    }

    private static boolean looksBad(String l) {
        if (l.isEmpty() || !l.contains("barkod")) {
            return false;
        }
        for (String w : BAD_WORDS) {
            if (l.contains(w)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ "Seri ekle" teklifi

    private void scheduleCheck() {
        if (checkPending) {
            return;
        }
        checkPending = true;
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                checkPending = false;
                checkScreen();
            }
        }, 450);
    }

    private static boolean quickIsBarcodeScreen(AccessibilityNodeInfo root) {
        try {
            List<AccessibilityNodeInfo> a = root.findAccessibilityNodeInfosByText("gereken barkod");
            if (a != null && !a.isEmpty()) {
                return true;
            }
            List<AccessibilityNodeInfo> b = root.findAccessibilityNodeInfosByText("kasa barkodunu");
            return b != null && !b.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private void checkScreen() {
        if (running || !prefs.getBoolean(Prefs.BARCODE_SERIAL, false)
                || !prefs.getBoolean(Prefs.ENABLED, true)) {
            hideOffer();
            return;
        }
        AccessibilityNodeInfo root;
        try {
            root = svc.getRootInActiveWindow();
        } catch (Exception e) {
            root = null;
        }
        if (root == null) {
            return;
        }
        if (!quickIsBarcodeScreen(root)) {
            handledKey = null;
            hideOffer();
            return;
        }
        Snapshot s;
        try {
            s = Snapshot.take(root);
        } catch (Exception e) {
            return;
        }
        if (!s.isBarcodeScreen()) {
            return;
        }
        String order = s.orderNo();
        String key = String.valueOf(root.getPackageName()) + "#" + order;
        if (key.equals(handledKey) || panel != null) {
            hideOffer();
            return;
        }
        showOffer(key, s.founds(order).size());
    }

    private void showOffer(final String key, int visible) {
        String label = visible > 0
                ? "Seri barkod · ekranda " + visible + " barkod"
                : "Seri barkod";
        if (offer != null) {
            offerText.setText(label);
            return;
        }
        Palette pal = pal();
        LinearLayout box = new LinearLayout(svc);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        int p = Util.dp(svc, 10);
        box.setPadding(Util.dp(svc, 14), p, p, p);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(pal.panelBg);
        bg.setCornerRadius(Util.dp(svc, 24));
        box.setBackground(bg);

        TextView tv = new TextView(svc);
        tv.setText(label);
        tv.setTextColor(pal.panelText);
        tv.setTextSize(14);
        box.addView(tv);
        offerText = tv;

        box.addView(makeButton("Seri ekle", pal.copyBg, pal.copyText, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                handledKey = key;
                hideOffer();
                start();
            }
        }));
        box.addView(makeButton("✕", pal.neutralBg, pal.neutralText, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                handledKey = key;
                hideOffer();
            }
        }));

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.y = Util.dp(svc, 56);
        try {
            wm.addView(box, lp);
            offer = box;
        } catch (Exception ignored) {
            offer = null;
            offerText = null;
        }
    }

    private void hideOffer() {
        if (offer != null) {
            try {
                wm.removeView(offer);
            } catch (Exception ignored) {
            }
            offer = null;
            offerText = null;
        }
    }

    /** Servis kapanırken her şeyi temizle. */
    void shutdown() {
        stop();
        ui.post(new Runnable() {
            @Override
            public void run() {
                hideOffer();
                removePanelNow();
            }
        });
    }

    // ------------------------------------------------------------------ çalıştırıcı

    void start() {
        if (running) {
            return;
        }
        running = true;
        cancelled = false;
        hideOfferAsync();
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    runInner();
                } catch (Cancel c) {
                    end("Durduruldum.");
                } catch (Fail f) {
                    end(f.getMessage());
                } catch (Throwable t) {
                    end("Beklenmeyen bir hata oldu (" + t.getClass().getSimpleName() + "). Durdum.");
                } finally {
                    running = false;
                }
            }
        }, "koppiy-seri-barkod");
        worker.start();
    }

    // ---- öğrenilenleri hatırla (her siparişte baştan öğrenmesin)

    private static final String L_EVENTS = "serial_learn_events_";
    private static final String L_CARD = "serial_learn_card_";
    private static final String L_CLEARS = "serial_learn_clears_";
    /** Bu cihazda olay yolu daha önce kanıtlandı mı (kaydedilmiş bilgi)? */
    private boolean learnedEvents;

    private String learnKey() {
        return pkg == null ? "?" : pkg;
    }

    private void loadLearned() {
        String k = learnKey();
        learnedEvents = prefs.getBoolean(L_EVENTS + k, false);
        cardOk = prefs.getBoolean(L_CARD + k, false) ? 1 : 0;
        int c = prefs.getInt(L_CLEARS + k, -1);
        clearsField = c < 0 ? null : Boolean.valueOf(c == 1);
    }

    private void saveLearned() {
        String k = learnKey();
        SharedPreferences.Editor e = prefs.edit();
        e.putBoolean(L_EVENTS + k, eventsWork && !eventsBroken);
        e.putBoolean(L_CARD + k, cardOk >= 1 && !cardBroken);
        if (clearsField == null) {
            e.remove(L_CLEARS + k);
        } else {
            e.putInt(L_CLEARS + k, clearsField ? 1 : 0);
        }
        e.apply();
    }

    /** Hızlı yolda bir şey beklendiği gibi gitmezse: öğrenilenleri sil, sonraki sefer baştan güvenli öğrensin. */
    private void forgetLearned() {
        String k = learnKey();
        prefs.edit().remove(L_EVENTS + k).remove(L_CARD + k).remove(L_CLEARS + k).apply();
        learnedEvents = false;
    }

    private void toast(final String text) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(svc, text, Toast.LENGTH_LONG).show();
                } catch (Exception ignored) {
                }
            }
        });
    }

    private static String secs(long ms) {
        return String.format(TR, "%.1f", ms / 1000f);
    }

    private void hideOfferAsync() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                hideOffer();
            }
        });
    }

    private void stop() {
        cancelled = true;
        if (worker != null) {
            worker.interrupt();
        }
    }

    // ---- ortadaki pencere

    private void removePanelNow() {
        if (panel != null) {
            try {
                wm.removeView(panel);
            } catch (Exception ignored) {
            }
            panel = null;
            statusText = null;
        }
    }

    private Button makeButton(String label, int bg, int fg, View.OnClickListener l) {
        Button b = new Button(svc);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(Util.dp(svc, 18));
        b.setBackground(d);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, Util.dp(svc, 40));
        lp.leftMargin = Util.dp(svc, 8);
        b.setLayoutParams(lp);
        b.setPadding(Util.dp(svc, 14), 0, Util.dp(svc, 14), 0);
        return b;
    }

    /** isStatus: sadece "Dur" düğmeli durum penceresi; yazısı sonradan yerinde güncellenebilir. */
    private void showPanel(final String text, final String[] labels, final Runnable[] actions,
                           final boolean primary, final boolean isStatus) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (isStatus && statusText != null && panel != null) {
                    statusText.setText(text);
                    return;
                }
                removePanelNow();
                Palette pal = pal();
                LinearLayout box = new LinearLayout(svc);
                box.setOrientation(LinearLayout.VERTICAL);
                int p = Util.dp(svc, 16);
                box.setPadding(p, p, p, p);
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(pal.panelBg);
                bg.setCornerRadius(Util.dp(svc, 18));
                box.setBackground(bg);

                TextView tv = new TextView(svc);
                tv.setText(text);
                tv.setTextColor(pal.panelText);
                tv.setTextSize(15);
                box.addView(tv);

                LinearLayout row = new LinearLayout(svc);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.END);
                row.setPadding(0, Util.dp(svc, 12), 0, 0);
                for (int i = 0; i < labels.length; i++) {
                    final Runnable a = actions[i];
                    boolean main = primary && i == 0;
                    row.addView(makeButton(labels[i],
                            main ? pal.copyBg : pal.neutralBg,
                            main ? pal.copyText : pal.neutralText,
                            new View.OnClickListener() {
                                @Override
                                public void onClick(View v) {
                                    a.run();
                                }
                            }));
                }
                box.addView(row);

                DisplayMetrics dm = svc.getResources().getDisplayMetrics();
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        Math.min(Util.dp(svc, 320), dm.widthPixels - Util.dp(svc, 32)),
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                        PixelFormat.TRANSLUCENT);
                // Normal mod (1.4.1) gibi: ekranın üstten %30'unda, kartları ve alttaki alanı kapatmadan.
                lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                lp.y = (int) (dm.heightPixels * 0.30f);
                try {
                    wm.addView(box, lp);
                    panel = box;
                    statusText = isStatus ? tv : null;
                } catch (Exception ignored) {
                }
            }
        });
    }

    private void status(String text) {
        showPanel(text, new String[]{"Dur"}, new Runnable[]{new Runnable() {
            @Override
            public void run() {
                stop();
            }
        }}, false, true);
    }

    private void end(String text) {
        showPanel(text, new String[]{"Tamam"}, new Runnable[]{new Runnable() {
            @Override
            public void run() {
                removePanelNow();
            }
        }}, true, false);
    }

    private boolean ask(String text, String yes, String no) {
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] result = new boolean[1];
        showPanel(text, new String[]{yes, no}, new Runnable[]{new Runnable() {
            @Override
            public void run() {
                result[0] = true;
                latch.countDown();
            }
        }, new Runnable() {
            @Override
            public void run() {
                result[0] = false;
                latch.countDown();
            }
        }}, true, false);
        try {
            while (!latch.await(200, TimeUnit.MILLISECONDS)) {
                if (cancelled) {
                    throw new Cancel();
                }
            }
        } catch (InterruptedException e) {
            throw new Cancel();
        }
        return result[0];
    }

    // ---- yardımcılar

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new Cancel();
        }
        if (cancelled) {
            throw new Cancel();
        }
    }

    private AccessibilityNodeInfo root() {
        try {
            return svc.getRootInActiveWindow();
        } catch (Exception e) {
            return null;
        }
    }

    private Snapshot snap() {
        AccessibilityNodeInfo r = root();
        return r == null ? null : Snapshot.take(r);
    }

    private Snapshot needScreen() {
        for (int i = 0; i < 8; i++) {
            Snapshot s = snap();
            if (s != null) {
                if (!s.isBarcodeScreen()) {
                    throw new Fail("Barkod ekranından çıkıldı, durdum.");
                }
                return s;
            }
            sleep(150);
        }
        throw new Fail("Ekranı okuyamadım, durdum.");
    }

    /** "Barkod tarandı" yazısı şu an ekranda mı? (Hızlı, tüm ağacı kopyalamadan.) */
    private boolean okVisible() {
        AccessibilityNodeInfo r = root();
        if (r == null) {
            return false;
        }
        try {
            List<AccessibilityNodeInfo> l = r.findAccessibilityNodeInfosByText(OK_TEXT);
            if (l == null) {
                return false;
            }
            // Gizli düğümler sayılmaz (uygulama mesajı gizli olarak ağaçta tutabiliyor).
            for (AccessibilityNodeInfo x : l) {
                if (x != null && x.isVisibleToUser()) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** Düğüm hâlâ ekranda ve görünür mü? (Tek, hafif bir sorgu.) */
    private static boolean refreshOk(Rec r) {
        try {
            return r.node.refresh() && r.node.isVisibleToUser();
        } catch (Exception e) {
            return false;
        }
    }

    /** Tüm ekranı kopyalamadan: hâlâ barkod ekranında mıyız? */
    private boolean stillBarcodeScreen() {
        AccessibilityNodeInfo r = root();
        return r != null && quickIsBarcodeScreen(r);
    }

    // ---- kaydırma

    private void swipe(boolean forward, Snapshot s, String order) {
        DisplayMetrics dm = svc.getResources().getDisplayMetrics();
        List<Found> f = s.founds(order);
        float y = f.isEmpty() ? dm.heightPixels * 0.2f : f.get(0).rec.b.centerY();
        float x1 = dm.widthPixels * (forward ? 0.85f : 0.15f);
        float x2 = dm.widthPixels * (forward ? 0.15f : 0.85f);
        Path p = new Path();
        p.moveTo(x1, y);
        p.lineTo(x2, y);
        GestureDescription.Builder gb = new GestureDescription.Builder();
        gb.addStroke(new GestureDescription.StrokeDescription(p, 0, 220));
        final CountDownLatch latch = new CountDownLatch(1);
        boolean ok = svc.dispatchGesture(gb.build(), new AccessibilityService.GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription g) {
                latch.countDown();
            }

            @Override
            public void onCancelled(GestureDescription g) {
                latch.countDown();
            }
        }, null);
        if (!ok) {
            return;
        }
        try {
            latch.await(1200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            throw new Cancel();
        }
    }

    /** Görünen barkodlar değişene kadar bekler; değişince kaydırmanın durmasını da bekler. */
    private boolean waitChange(String sig0, String order, long maxMs) {
        long end = System.currentTimeMillis() + maxMs;
        String last = null;
        boolean changed = false;
        while (System.currentTimeMillis() < end) {
            sleep(70);
            String sig = needScreen().signature(order);
            if (!changed) {
                if (!sig.equals(sig0)) {
                    changed = true;
                    last = sig;
                    end = System.currentTimeMillis() + 900;
                }
            } else {
                if (sig.equals(last)) {
                    return true; // durdu
                }
                last = sig;
            }
        }
        return changed;
    }

    /** Barkodu içeren, kaydırılabilir ilk üst düğüm (yoksa null). */
    private static Rec listOf(Snapshot s, String order) {
        List<Found> f = s.founds(order);
        if (f.isEmpty()) {
            return null;
        }
        for (Rec a = f.get(0).rec; a != null; a = a.parent) {
            if (a.scroll) {
                return a;
            }
        }
        return null;
    }

    /**
     * Android'in kendi yatay liste türleri: kaydırılabildiklerinde kaydırma eylemini mutlaka bildirirler.
     * (Dikey sayfa kaydırması sayılmaz; yalnızca kartların yatay listesi.)
     */
    private static boolean isStdList(Rec r) {
        return r.cls.contains("HorizontalScrollView") || r.cls.contains("RecyclerView");
    }

    /**
     * Barkod kartlarının üstünde standart bir liste var ama "kaydırılabilir" değil mi?
     * Android bu durumda içeriğin tamamen sığdığını söyler: kaydırmaya gerek yok.
     */
    private static boolean fitsOnScreen(Snapshot s, String order) {
        List<Found> f = s.founds(order);
        if (f.isEmpty()) {
            return false;
        }
        for (Rec a = f.get(0).rec.parent; a != null; a = a.parent) {
            if (isStdList(a)) {
                return !a.scroll && !hasAction(a.node, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                        && !hasAction(a.node, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
            }
        }
        return false;
    }

    private static boolean hasAction(AccessibilityNodeInfo n, int id) {
        try {
            for (AccessibilityNodeInfo.AccessibilityAction a : n.getActionList()) {
                if (a.getId() == id) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private boolean scrollStep(boolean forward, String order) {
        Snapshot s0 = needScreen();
        String sig0 = s0.signature(order);
        int want = forward ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
        int other = forward ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
        Rec list = listOf(s0, order);
        if (list == null && fitsOnScreen(s0, order)) {
            // Kartların listesi var ama kaydırılamıyor: hepsi zaten ekranda, boşuna kaydırıp beklemeyelim.
            return false;
        }
        if (list != null && !hasAction(list.node, want) && !hasAction(list.node, other)
                && isStdList(list)) {
            return false;
        }
        if (list != null) {
            boolean canWant = hasAction(list.node, want);
            // Barkodların bulunduğu liste "o yöne kayamam" diyorsa kenardayız: boşuna beklemeyelim.
            if (!canWant && hasAction(list.node, other)) {
                return false;
            }
            if (canWant && list.node.performAction(want) && waitChange(sig0, order, 700)) {
                return true;
            }
        } else {
            Rec sc = s0.findScrollable(order);
            if (sc != null && sc.node.performAction(want) && waitChange(sig0, order, 700)) {
                return true;
            }
        }
        // Yedek: parmakla kaydırma
        swipe(forward, s0, order);
        return waitChange(sig0, order, 700);
    }

    /** Kart içi düğüm sayısı (normal moddaki gibi); okutulmuş kartta tik yüzünden fazla çıkar. */
    private void collect(Snapshot s, String order, Map<String, Integer> found) {
        for (Found f : s.founds(order)) {
            Integer old = found.get(f.code);
            int n = s.cardNodes(f);
            found.put(f.code, old == null ? n : Math.max(old, n));
        }
    }

    /** Okutulmamış kartın düğüm sayısı (toplama sırasında en az görülen). -1 = bilinmiyor. */
    private int baseline = -1;

    private boolean isScanned(Snapshot s, Found f) {
        int n = s.cardNodes(f);
        return baseline >= 0 && n > baseline;
    }

    // ---- ekleme

    private void waitToastGone() {
        long end = System.currentTimeMillis() + 3500;
        while (System.currentTimeMillis() < end) {
            if (!okVisible()) {
                return;
            }
            sleep(100);
        }
        throw new Fail("\"Barkod tarandı\" yazısı ekranda kalıyor, sonucu doğrulayamıyorum. Durdum.");
    }

    private static String fieldValue(AccessibilityNodeInfo n) {
        if (n == null) {
            return null;
        }
        n.refresh();
        CharSequence t = n.getText();
        return t == null ? null : t.toString().replace(" ", "");
    }

    /** Barkodu alana yazar ve geri okuyarak doğrular. Alanın düğümünü döndürür. */
    private AccessibilityNodeInfo putText(Rec e, String code) {
        if (e == null) {
            throw new Fail("Barkod yazma alanını bulamadım. Durdum.");
        }
        AccessibilityNodeInfo node = e.node;
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, code);
        boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        if (!ok) {
            BarcodeRunner.click(e);
            sleep(250);
            Rec e2 = needScreen().findEdit();
            if (e2 != null) {
                node = e2.node;
                ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            }
        }
        if (!ok) {
            throw new Fail("Alana yazamadım. Durdum.");
        }
        // Yazılanı geri oku: doğru numara görünene kadar kısa kısa bak.
        long end = System.currentTimeMillis() + 600;
        while (true) {
            String v = fieldValue(node);
            if (code.equals(v)) {
                return node;
            }
            if (v != null && v.matches("\\d{6,}") && !code.startsWith(v)) {
                throw new Fail("Alana yanlış numara yazıldı (" + v + "). Durdum.");
            }
            if (System.currentTimeMillis() >= end) {
                // Bazı uygulamalar alanın içeriğini göstermiyor; eski mod gibi kabul et.
                return node;
            }
            sleep(20);
        }
    }

    /**
     * Ekle'den sonra başarıyı bekler. Kabul edilen işaretler:
     *  1) uygulamadan "Barkod tarandı" olayı gelmesi,
     *  2) basmadan önce ekranda olmayan "Barkod tarandı" yazısının belirmesi,
     *  3) o barkodun kartında "okutuldu" tikinin belirmesi (kart içi düğüm sayısı artar).
     * Uygulama bir hata/uyarı yazısı gösterirse hemen durur.
     */
    private void waitSuccess(String code, int clicks, boolean okWasVisible, boolean watchCard,
                             int cardBefore, String order, int index, int total) {
        long end = System.currentTimeMillis() + 4500;
        int round = 0;
        while (System.currentTimeMillis() < end) {
            // Olay sayacı ucuz (telefona soru sormaz): sık bak. Ekranı okuyan kontroller daha seyrek.
            sleep(15);
            round++;
            String bad = badEvent;
            if (bad != null) {
                throw new Fail("Uygulama uyarı verdi: “" + bad + "”\n" + code + " eklenmemiş olabilir. "
                        + index + "/" + total + " eklendi, durdum.");
            }
            // Olay sayacı: her Ekle'ye bir olay. Bu basış dahil o kadar olay gelmiş olmalı.
            if (eventsWork && okEvents.get() - evStart >= clicks) {
                return;
            }
            if (!okWasVisible && round % 3 == 0 && okVisible()) {
                return;
            }
            if (watchCard && round % 9 == 0) {
                Snapshot s = snap();
                if (s != null) {
                    for (Found f : s.founds(order)) {
                        if (f.code.equals(code) && s.cardNodes(f) > cardBefore) {
                            return;
                        }
                    }
                }
            }
        }
        // Hızlı yol bu sefer tutmadı: kayıtlı bilgileri sil ki bir sonraki sefer güvenli yoldan yeniden öğrensin.
        forgetLearned();
        throw new Fail(code + " için \"Barkod tarandı\" yazısını göremedim. Eklenmemiş olabilir, durdum. "
                + index + "/" + total + " eklendi.");
    }

    /** Uygulama alanı kendisi boşaltıyorsa, boşaltması bitmeden yeni barkod yazmayalım. */
    private void settleField(AccessibilityNodeInfo field, String code) {
        if (field == null) {
            sleep(60);
            return;
        }
        if (Boolean.FALSE.equals(clearsField)) {
            sleep(60);
            return;
        }
        long end = System.currentTimeMillis() + (clearsField == null ? 700 : 900);
        while (System.currentTimeMillis() < end) {
            String v = fieldValue(field);
            if (v == null || !v.equals(code)) {
                if (clearsField == null) {
                    clearsField = Boolean.TRUE;
                }
                sleep(20);
                return;
            }
            sleep(20);
        }
        // Alan boşalmadı: uygulama boşaltmıyor (ya da artık boşaltmıyor), bundan sonra beklemeyelim.
        clearsField = Boolean.FALSE;
    }

    // ---- ana akış

    private void runInner() {
        okEvents.set(0);
        badEvent = null;
        clearsField = null;
        long tStart = System.currentTimeMillis();
        status("Seri barkod: barkodlar okunuyor…");
        Snapshot first = needScreen();
        String order = first.orderNo();
        AccessibilityNodeInfo r0 = root();
        pkg = (r0 == null || r0.getPackageName() == null) ? null : r0.getPackageName().toString();
        // Önceki siparişlerde öğrenilenler (olay yolu, kart işareti, alanın boşalması)
        cardBroken = false;
        eventsBroken = false;
        loadLearned();

        // 1) Listeyi en başa al
        for (int i = 0; i < 15; i++) {
            if (!scrollStep(false, order)) {
                break;
            }
        }

        // 2) Başından sonuna kaydırarak tüm barkodları topla
        Map<String, Integer> found = new LinkedHashMap<>();
        collect(needScreen(), order, found);
        for (int i = 0; i < 40; i++) {
            if (!scrollStep(true, order)) {
                break;
            }
            collect(needScreen(), order, found);
        }
        if (found.isEmpty()) {
            throw new Fail("Ekranda barkod bulamadım. Ayarlar'daki \"Ekranı incele\" ile ekranı bana gönderebilirsin.");
        }

        // 3) Tam okunmayanları ayıkla: en sık görülen uzunluğa uymayanlar atlanır
        Map<Integer, Integer> lens = new LinkedHashMap<>();
        for (String c : found.keySet()) {
            Integer n = lens.get(c.length());
            lens.put(c.length(), n == null ? 1 : n + 1);
        }
        int modal = -1;
        int modalCount = 0;
        for (Map.Entry<Integer, Integer> e : lens.entrySet()) {
            if (e.getValue() > modalCount || (e.getValue() == modalCount && e.getKey() > modal)) {
                modal = e.getKey();
                modalCount = e.getValue();
            }
        }
        // Okutulmuş kartta tik ek bir görsel öğe olduğu için sayı fazla çıkar: en azı "okutulmamış"
        baseline = -1;
        for (Map.Entry<String, Integer> e : found.entrySet()) {
            if (e.getKey().length() == modal && e.getValue() >= 0
                    && (baseline < 0 || e.getValue() < baseline)) {
                baseline = e.getValue();
            }
        }
        int skipped = 0;
        int total = 0;
        List<String> pending = new ArrayList<>();
        for (Map.Entry<String, Integer> e : found.entrySet()) {
            if (e.getKey().length() != modal) {
                skipped++;
                continue;
            }
            total++;
            boolean scanned = baseline >= 0 && e.getValue() > baseline;
            if (!scanned) {
                pending.add(e.getKey());
            }
        }
        int already = total - pending.size();

        StringBuilder head = new StringBuilder();
        head.append(total).append(" barkod");
        if (already > 0) {
            head.append(", ").append(already).append(" zaten okutulmuş");
        }
        if (skipped > 0) {
            head.append(", ").append(skipped).append(" tam okunamadı (atlandı)");
        }

        if (pending.isEmpty()) {
            finishStage(head + ". Eklenecek barkod kalmamış.");
            return;
        }
        // Basış onaydır, sormadan ekler. Ama bazı barkodlar tam okunamadıysa yine de sorar.
        if (skipped > 0) {
            if (!ask(head + ". " + pending.size() + " tanesi eklensin mi?", "Ekle", "İptal")) {
                throw new Fail("Eklemedim.");
            }
            status("Seri ekleniyor…");
        }

        // 4) Seri ekle (basış onaydı, ayrıca sormuyoruz)
        // Ekranda şu an görünen kartlar önce: onların "okutuldu" işaretini izleyebiliriz.
        Snapshot last = needScreen();
        Set<String> onScreen = new HashSet<>();
        for (Found f : last.founds(order)) {
            onScreen.add(f.code);
        }
        List<String> ordered = new ArrayList<>();
        for (String c : pending) {
            if (onScreen.contains(c)) {
                ordered.add(c);
            }
        }
        for (String c : pending) {
            if (!onScreen.contains(c)) {
                ordered.add(c);
            }
        }
        pending = ordered;

        int n = pending.size();
        Set<String> done = new HashSet<>();
        long t0 = System.currentTimeMillis();
        evStart = okEvents.get();
        eventStreak = 0;
        eventsWork = learnedEvents;
        int clicks = 0;
        String prevCode = null;
        boolean prevWatched = false;
        int prevCardBefore = -1;
        boolean prevSafe = false;
        int prevEv = 0;
        // Yazma alanı ve Ekle düğmesi bir kez bulunur, sonra tekrar kullanılır (her seferinde ekranı
        // baştan okumamak için). Ekrandan kalkmışlarsa yeniden bulunur.
        Rec fieldRec = null;
        Rec ekleRec = null;
        for (int i = 0; i < n; i++) {
            String code = pending.get(i);
            if (!done.add(code)) {
                continue;
            }
            status("Seri ekleniyor " + (i + 1) + "/" + n + "\n" + code);

            // Hafif yol: olay yolu kanıtlıysa kart izlemeye gerek yok; tüm ekranı okumadan,
            // sadece hâlâ barkod ekranında mıyız ve alan/düğme yerinde mi diye bakılır.
            boolean light = eventsWork && fieldRec != null && ekleRec != null
                    && refreshOk(fieldRec) && refreshOk(ekleRec) && stillBarcodeScreen();

            Snapshot s = null;
            boolean okNow = false;
            boolean watchCard = false;
            int cardBefore = -1;
            if (!light) {
                s = needScreen();
                okNow = s.hasVisibleText(OK_TEXT);

                // --- Önceki barkoddan öğren: kartı işaretlendi mi?
                if (prevWatched) {
                    for (Found f : s.founds(order)) {
                        if (f.code.equals(prevCode)) {
                            if (s.cardNodes(f) > prevCardBefore) {
                                cardOk++;
                            } else {
                                cardBroken = true;
                            }
                            break;
                        }
                    }
                    prevWatched = false;
                }

                boolean cardVisible = false;
                boolean cardScanned = false;
                for (Found f : s.founds(order)) {
                    if (f.code.equals(code)) {
                        cardBefore = s.cardNodes(f);
                        cardVisible = cardBefore >= 0;
                        cardScanned = isScanned(s, f);
                        break;
                    }
                }
                watchCard = cardVisible && !cardScanned;
                if (cardVisible && cardScanned) {
                    // Bu arada okutulmuş görünüyor: tekrar ekleme.
                    continue;
                }
                fieldRec = s.findEdit();
                ekleRec = s.findButton("ekle");
            }
            boolean cardWorks = cardOk >= 1 && !cardBroken;

            // Hızlı yol kanıtlanmadıysa "Barkod tarandı" yazısının gitmesini bekle (eski güvenli yol).
            boolean fast = eventsWork || (cardWorks && watchCard);
            if (okNow && !fast) {
                waitToastGone();
                s = needScreen();
                okNow = false;
                fieldRec = s.findEdit();
                ekleRec = s.findButton("ekle");
            }

            AccessibilityNodeInfo field = putText(fieldRec, code);

            Rec ekle = ekleRec;
            if (ekle == null || !refreshOk(ekle)) {
                ekle = needScreen().findButton("ekle");
                ekleRec = ekle;
            }
            if (ekle == null) {
                throw new Fail("Ekle düğmesini bulamadım. Durdum. " + clicks + "/" + n + " eklendi.");
            }
            // Son kontrol: basmadan hemen önce alanda hâlâ bu barkod mu var?
            String v = fieldValue(field);
            if (v != null && v.matches("\\d{6,}") && !v.equals(code)) {
                throw new Fail("Basmadan önce alanda farklı numara gördüm (" + v + "). Durdum. "
                        + clicks + "/" + n + " eklendi.");
            }
            boolean okBefore = okNow || okVisible();

            // --- Olaylardan öğren: önceki güvenli basışa tam bir olay mı geldi?
            int evNow = okEvents.get();
            if (prevCode != null && prevSafe && !eventsBroken) {
                if (evNow - prevEv == 1) {
                    eventStreak++;
                } else {
                    eventsBroken = true;
                }
            }
            if (evNow - evStart > clicks) {
                eventsBroken = true; // basıştan fazla olay: sayaca güvenilmez
            }
            if (eventsBroken && learnedEvents) {
                forgetLearned();
            }
            eventsWork = !eventsBroken && (learnedEvents || eventStreak >= 2);
            if (!eventsWork && okBefore && !(watchCard && cardWorks)) {
                // Olay yolu az önce güvenilmez çıktı ve yazı hâlâ ekranda: eski güvenli yola dön,
                // yazının gitmesini bekle ki bu basışın sonucunu doğrulayabilelim.
                waitToastGone();
                okBefore = false;
            }

            badEvent = null;
            prevEv = okEvents.get();
            prevSafe = !okBefore;
            if (!BarcodeRunner.click(ekle)) {
                throw new Fail("Ekle düğmesine basamadım. Durdum. " + clicks + "/" + n + " eklendi.");
            }
            clicks++;
            waitSuccess(code, clicks, okBefore, watchCard && cardWorks, cardBefore, order, clicks - 1, n);
            prevCode = code;
            prevWatched = watchCard;
            prevCardBefore = cardBefore;
            settleField(field, code);
            saveLearned();
        }
        long tEnd = System.currentTimeMillis();
        long secs = Math.max(1, (tEnd - t0 + 500) / 1000);
        String msg = clicks + " barkod eklendi (" + secs + " sn).";
        if (clicks < n) {
            msg += " " + (n - clicks) + " tanesi bu arada okutulmuş göründüğü için eklenmedi.";
        }
        toast("Koppiy: " + clicks + " barkod · okuma " + secs(t0 - tStart) + " sn · ekleme "
                + secs(tEnd - t0) + " sn" + (clicks > 0 ? " (barkod başı " + secs((tEnd - t0) / clicks) + " sn)" : ""));
        finishStage(msg);
    }

    private void hidePanelAsync() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                removePanelNow();
            }
        });
    }

    private void finishStage(String done) {
        boolean askFinish = prefs.getBoolean(Prefs.BARCODE_ASK, false);
        if (askFinish) {
            if (!ask(done + " Teslim almayı bitirelim mi?", "Bitir", "Hayır")) {
                end(done + " Bitirmedim.");
                return;
            }
        }
        status("Teslim almayı bitiriyorum…");
        Snapshot s = needScreen();
        Rec btn = s.findContains("teslim almayı bitir");
        if (btn == null) {
            throw new Fail("\"Teslim Almayı Bitir\" düğmesini bulamadım. Durdum.");
        }
        Set<String> before = s.labels();
        if (!BarcodeRunner.click(btn)) {
            throw new Fail("\"Teslim Almayı Bitir\" düğmesine basamadım.");
        }
        boolean autoConfirm = prefs.getBoolean(Prefs.BARCODE_AUTO_CONFIRM, false);
        boolean confirmed = false;
        for (int i = 0; i < 14; i++) {
            sleep(400);
            Snapshot n = snap();
            if (n == null) {
                continue;
            }
            if (!n.isBarcodeScreen()) {
                hidePanelAsync();
                return;
            }
            List<String> fresh = n.freshTexts(before);
            if (fresh.isEmpty()) {
                continue;
            }
            // Mağaza onay sorusu ("paketi sorunsuz aldınız mı"): ayar açıksa Evet der.
            // Donuk çantası uyarısına ASLA dokunmaz, o onay her zaman kullanıcıda.
            StringBuilder sb = new StringBuilder();
            for (String f : fresh) {
                sb.append(lower(f)).append(' ');
            }
            String joined = sb.toString();
            if (autoConfirm && !confirmed && joined.contains("sorunsuz")
                    && !joined.contains("donuk") && !joined.contains("çanta")) {
                Rec yes = n.findNewButton(before, "evet", "onaylıyorum", "onayla", "evet, onaylıyorum");
                if (yes != null && BarcodeRunner.click(yes)) {
                    confirmed = true;
                    sleep(700);
                    Snapshot after = snap();
                    before = after == null ? n.labels() : after.labels();
                    continue;
                }
            }
            // Uygulamanın kendi sorusu/uyarısı çıktı: onay kullanıcıda, sessizce çekil.
            hidePanelAsync();
            return;
        }
        if (confirmed) {
            hidePanelAsync();
            return;
        }
        end("Bitir'e bastım ama ekranda değişiklik göremedim. Kontrol et.");
    }
}
