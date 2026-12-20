package com.darshan.compresser;

import android.app.Activity;
import android.content.*;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.Log;
import android.view.*;
import android.widget.*;
import androidx.core.content.FileProvider;

import com.google.android.gms.ads.*;
import com.google.android.gms.ads.interstitial.InterstitialAd;
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback;
import com.google.android.gms.ads.rewarded.RewardedAd;
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback;
import com.google.android.gms.ads.nativead.NativeAd;
import com.google.android.gms.ads.nativead.NativeAdView;
import com.google.android.gms.ads.nativead.MediaView;
import com.google.android.gms.ads.appopen.AppOpenAd;
import com.google.android.gms.ads.appopen.AppOpenAd.AppOpenAdLoadCallback;
import com.google.android.ump.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.ExecutorService;

public class MainActivity extends Activity {
    private static final int PICK = 501;
    // Interstitial pacing: one ad every 3 or 4 finished compressions (re-rolled after each ad),
    // plus an occasional random one. A cooldown keeps it from ever feeling spammy.
    private static final int INTERSTITIAL_MIN_EVERY = 3;
    private static final int INTERSTITIAL_MAX_EVERY = 4;
    private static final double RANDOM_INTERSTITIAL_CHANCE = 0.20;
    private static final long INTERSTITIAL_COOLDOWN_MS = 90_000L;
    private static final long RANDOM_AD_STARTUP_GRACE_MS = 30_000L;
    private static final int NATIVE_AD_INTERVAL = 3;
    private static final int LARGE_BATCH_MIN_FILES = 7;
    private static final int LARGE_BATCHES_FOR_REWARD = 4;
    private static final long AD_FREE_DURATION_MS = 30L * 60L * 1000L;
    private static final String AD_PREFS = "dd_compressor_ad_rewards";

    private ScrollView mainScroll;
    private FrameLayout adContainer;
    private FrameLayout topAdContainer;
    private AdView topBannerAdView;
    private LinearLayout nativeFooterSlot;
    private int statusBarInsetPx = 0;
    private int navigationBarInsetPx = 0;
    private Button adPrivacyButton;
    private ConsentInformation consentInformation;
    private AdView bannerAdView;
    private InterstitialAd interstitialAd;
    private RewardedAd rewardedAd;
    private AppOpenAd appOpenAd;
    private boolean adsSdkReady = false;
    private boolean loadingRewardedAd = false;
    private boolean loadingNativeAd = false;
    private boolean loadingAppOpenAd = false;
    private boolean showingFullScreenAd = false;
    private boolean activityResumed = false;
    private boolean adFreeUiWasActive = false;
    private boolean suppressNextBackgroundCount = false;
    private boolean compressionRunning = false;
    private final Runnable adFreeExpiryRunnable = this::refreshAdFreeUi;
    private int completedCompressionCountForAds = 0;
    private final Random adRandom = new Random();
    private int interstitialThreshold = INTERSTITIAL_MIN_EVERY
            + adRandom.nextInt(INTERSTITIAL_MAX_EVERY - INTERSTITIAL_MIN_EVERY + 1);
    private boolean interstitialDue = false;
    private long lastInterstitialShownMs = 0L;
    private final long appStartMs = SystemClock.elapsedRealtime();
    private int completedCompressionResultsForNativeAds = 0;
    private int completedLargeBatchCount = 0;
    private long adFreeUntilMs = 0L;
    private final ArrayList<View> nativeAdCards = new ArrayList<>();

    private final ArrayList<Item> items = new ArrayList<>();
    private LinearLayout list;
    private Button compressButton;
    private ProgressBar progress;
    private TextView status;
    private final ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final ExecutorService thumbExecutor = java.util.concurrent.Executors.newFixedThreadPool(2);
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(Color.rgb(16,18,20));
        getWindow().setNavigationBarColor(Color.rgb(16,18,20));
        adFreeUntilMs = getSharedPreferences(AD_PREFS, MODE_PRIVATE).getLong("ad_free_until", 0L);
        completedLargeBatchCount = getSharedPreferences(AD_PREFS, MODE_PRIVATE).getInt("large_batch_count", 0);
        if (isAdFreeActive()) scheduleAdFreeExpiry();
        // Anything left in the cache by a previous session (old results, trial encodes) is garbage now.
        executor.execute(() -> FileUtils.clearTemp(getApplicationContext(), null));
        buildUi();
        initializeAdConsent();
        handleIncoming(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIncoming(intent);
    }

    @Override protected void onResume() {
        super.onResume();
        activityResumed = true;
        refreshAdFreeUi();
        maybeShowAppOpenAd();
    }

    @Override protected void onPause() {
        activityResumed = false;
        super.onPause();
    }

    @Override public void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (suppressNextBackgroundCount) {
            suppressNextBackgroundCount = false;
            return;
        }
        if (!showingFullScreenAd && !isAdFreeActive()) {
            int count = getSharedPreferences(AD_PREFS, MODE_PRIVATE).getInt("background_count", 0);
            getSharedPreferences(AD_PREFS, MODE_PRIVATE).edit()
                    .putInt("background_count", Math.min(4, count + 1)).apply();
        }
    }

    @Override protected void onDestroy() {
        thumbExecutor.shutdownNow();
        if (isFinishing()) FileUtils.clearTemp(getApplicationContext(), null);
        if (bannerAdView != null) { bannerAdView.destroy(); bannerAdView = null; }
        if (topBannerAdView != null) { topBannerAdView.destroy(); topBannerAdView = null; }
        clearNativeAds();
        super.onDestroy();
    }

    private String bannerAdUnitId() { return BuildConfig.ADMOB_BANNER_AD_UNIT_ID; }
    private String interstitialAdUnitId() { return BuildConfig.ADMOB_INTERSTITIAL_AD_UNIT_ID; }
    private String rewardedAdUnitId() { return BuildConfig.ADMOB_REWARDED_AD_UNIT_ID; }
    private String nativeAdUnitId() { return BuildConfig.ADMOB_NATIVE_AD_UNIT_ID; }
    private String appOpenAdUnitId() { return BuildConfig.ADMOB_APP_OPEN_AD_UNIT_ID; }

    private boolean isAdFreeActive() {
        return System.currentTimeMillis() < adFreeUntilMs;
    }

    private void grantAdFreePass(String reason) {
        adFreeUntilMs = Math.max(adFreeUntilMs, System.currentTimeMillis()) + AD_FREE_DURATION_MS;
        getSharedPreferences(AD_PREFS, MODE_PRIVATE).edit().putLong("ad_free_until", adFreeUntilMs).apply();
        scheduleAdFreeExpiry();
        interstitialAd = null;
        appOpenAd = null;
        clearNativeAds();
        refreshAdFreeUi();
        toast("Reward active: banner ads only for 30 minutes.");
        Log.i("DDCompressorAds", "Ad-free pass granted: " + reason);
    }

    private void scheduleAdFreeExpiry() {
        main.removeCallbacks(adFreeExpiryRunnable);
        long remaining = adFreeUntilMs - System.currentTimeMillis();
        if (remaining > 0) main.postDelayed(adFreeExpiryRunnable, remaining);
    }

    private void refreshAdFreeUi() {
        boolean adFree = isAdFreeActive();
        if (adFree) scheduleAdFreeExpiry();

        // Reward mode never hides either banner; only native/full-screen ads are suppressed.
        if (topAdContainer != null && topBannerAdView != null && topBannerAdView.getParent() == topAdContainer) {
            topAdContainer.setVisibility(View.VISIBLE);
        }
        if (adContainer != null && bannerAdView != null && bannerAdView.getParent() == adContainer) {
            adContainer.setVisibility(View.VISIBLE);
        }
        updateBannerLayoutPadding();
        for (View view : nativeAdCards) view.setVisibility(adFree ? View.GONE : View.VISIBLE);
        adFreeUiWasActive = adFree;
        if (!adFree && adsSdkReady) {
            loadBannerAds();
            if (interstitialAd == null) loadInterstitialAd();
            if (appOpenAd == null) loadAppOpenAd();
            loadNativeAdAtFooter();
        }
    }

    private void loadRewardedAd() {
        if (!adsSdkReady || loadingRewardedAd || rewardedAd != null || isFinishing()) return;
        loadingRewardedAd = true;
        RewardedAd.load(this, rewardedAdUnitId(), new AdRequest.Builder().build(),
                new RewardedAdLoadCallback() {
                    @Override public void onAdLoaded(RewardedAd ad) {
                        loadingRewardedAd = false;
                        rewardedAd = ad;
                    }
                    @Override public void onAdFailedToLoad(LoadAdError error) {
                        loadingRewardedAd = false;
                        rewardedAd = null;
                        Log.w("DDCompressorAds", "Rewarded ad failed: " + error.getMessage());
                    }
                });
    }

    private void loadAppOpenAd() {
        if (!adsSdkReady || loadingAppOpenAd || appOpenAd != null || isFinishing() || isAdFreeActive()) return;
        loadingAppOpenAd = true;
        AppOpenAd.load(this, appOpenAdUnitId(), new AdRequest.Builder().build(),
                new AppOpenAdLoadCallback() {
                    @Override public void onAdLoaded(AppOpenAd ad) {
                        loadingAppOpenAd = false;
                        appOpenAd = ad;
                        maybeShowAppOpenAd();
                    }
                    @Override public void onAdFailedToLoad(LoadAdError error) {
                        loadingAppOpenAd = false;
                        appOpenAd = null;
                        Log.w("DDCompressorAds", "App open ad failed: " + error.getMessage());
                    }
                });
    }

    private void maybeShowAppOpenAd() {
        if (!adsSdkReady || isFinishing() || !activityResumed || isAdFreeActive() || showingFullScreenAd) return;
        int backgroundCount = getSharedPreferences(AD_PREFS, MODE_PRIVATE).getInt("background_count", 0);
        if (backgroundCount < 4) return;
        if (appOpenAd == null) {
            loadAppOpenAd();
            return;
        }
        AppOpenAd ad = appOpenAd;
        appOpenAd = null;
        showingFullScreenAd = true;
        ad.setFullScreenContentCallback(new FullScreenContentCallback() {
            @Override public void onAdDismissedFullScreenContent() {
                showingFullScreenAd = false;
                getSharedPreferences(AD_PREFS, MODE_PRIVATE).edit().putInt("background_count", 0).apply();
                loadAppOpenAd();
            }
            @Override public void onAdFailedToShowFullScreenContent(AdError error) {
                showingFullScreenAd = false;
                Log.w("DDCompressorAds", "App open show failed: " + error.getMessage());
                loadAppOpenAd();
            }
        });
        ad.show(this);
    }

    private void showRewardedAdForAdFree() {
        if (isAdFreeActive()) {
            toast("Banner-only mode is already active.");
            return;
        }
        if (rewardedAd == null) {
            loadRewardedAd();
            toast("Rewarded ad is loading. Please try again shortly.");
            return;
        }
        RewardedAd ad = rewardedAd;
        rewardedAd = null;
        final boolean[] earned = {false};
        showingFullScreenAd = true;
        ad.setFullScreenContentCallback(new FullScreenContentCallback() {
            @Override public void onAdDismissedFullScreenContent() {
                showingFullScreenAd = false;
                if (earned[0]) grantAdFreePass("rewarded-ad");
                loadRewardedAd();
            }
            @Override public void onAdFailedToShowFullScreenContent(AdError error) {
                showingFullScreenAd = false;
                Log.w("DDCompressorAds", "Rewarded show failed: " + error.getMessage());
                loadRewardedAd();
            }
        });
        ad.show(this, rewardItem -> earned[0] = true);
    }

    private void loadNativeAdAfter(Item item) {
        if (!adsSdkReady || isAdFreeActive() || isFinishing() || item == null || item.card == null) return;
        AdLoader loader = new AdLoader.Builder(this, nativeAdUnitId())
                .forNativeAd(nativeAd -> {
                    if (isFinishing() || isAdFreeActive() || item.card == null) {
                        nativeAd.destroy();
                        return;
                    }
                    addNativeAdCardAfter(item, nativeAd);
                })
                .withAdListener(new AdListener() {
                    @Override public void onAdFailedToLoad(LoadAdError error) {
                        Log.w("DDCompressorAds", "Native ad failed: " + error.getMessage());
                    }
                }).build();
        loader.loadAd(new AdRequest.Builder().build());
    }

    private void loadNativeAdAtFooter() {
        if (!adsSdkReady || isAdFreeActive() || isFinishing() || nativeFooterSlot == null
                || nativeFooterSlot.getChildCount() > 0 || loadingNativeAd) return;
        loadingNativeAd = true;
        AdLoader loader = new AdLoader.Builder(this, nativeAdUnitId())
                .forNativeAd(nativeAd -> {
                    loadingNativeAd = false;
                    if (isFinishing() || isAdFreeActive() || nativeFooterSlot == null) {
                        nativeAd.destroy();
                        return;
                    }
                    LinearLayout adCard = createNativeAdCard(nativeAd);
                    nativeFooterSlot.addView(adCard, new LinearLayout.LayoutParams(-1, -2));
                    nativeFooterSlot.setVisibility(View.VISIBLE);
                })
                .withAdListener(new AdListener() {
                    @Override public void onAdFailedToLoad(LoadAdError error) {
                        loadingNativeAd = false;
                        Log.w("DDCompressorAds", "Footer native ad failed: " + error.getMessage());
                    }
                }).build();
        loader.loadAd(new AdRequest.Builder().build());
    }

    private void addNativeAdCardAfter(Item item, NativeAd nativeAd) {
        LinearLayout adCard = createNativeAdCard(nativeAd);
        int index = list.indexOfChild(item.card);
        if (index >= 0) {
            list.addView(adCard, index + 1, margin(0,0,0,8));
        } else {
            nativeAdCards.remove(adCard);
            nativeAd.destroy();
        }
    }

    private LinearLayout createNativeAdCard(NativeAd nativeAd) {
        NativeAdView adView = new NativeAdView(this);
        LinearLayout adCard = card();
        adCard.addView(text("Ad", 9, Color.rgb(227,162,74)));
        LinearLayout adContent = new LinearLayout(this);
        adContent.setOrientation(LinearLayout.VERTICAL);

        TextView headline = text(nativeAd.getHeadline() == null ? "" : nativeAd.getHeadline(), 13, Color.WHITE);
        headline.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        adContent.addView(headline);

        MediaView mediaView = new MediaView(this);
        mediaView.setMinimumHeight(dp(120));
        adContent.addView(mediaView, new LinearLayout.LayoutParams(-1, dp(170)));

        TextView body = text("", 10.5f, Color.rgb(154,161,168));
        if (nativeAd.getBody() != null) {
            body.setText(nativeAd.getBody());
            body.setVisibility(View.VISIBLE);
        } else body.setVisibility(View.GONE);
        adContent.addView(body, margin(0,3,0,0));

        TextView cta = text("", 11, Color.rgb(227,162,74));
        cta.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        if (nativeAd.getCallToAction() != null) {
            cta.setText(nativeAd.getCallToAction());
            cta.setVisibility(View.VISIBLE);
        } else cta.setVisibility(View.GONE);
        adContent.addView(cta, margin(0,5,0,0));

        adView.setHeadlineView(headline);
        adView.setMediaView(mediaView);
        adView.setBodyView(body);
        adView.setCallToActionView(cta);
        adView.addView(adContent);
        adView.setNativeAd(nativeAd);

        adCard.addView(adView);
        adCard.setTag(nativeAd);
        nativeAdCards.add(adCard);
        return adCard;
    }

    private void clearNativeAds() {
        for (View view : new ArrayList<>(nativeAdCards)) {
            try {
                Object tag = view.getTag();
                if (tag instanceof NativeAd) ((NativeAd) tag).destroy();
                if (view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
            } catch (Throwable ignored) { }
        }
        nativeAdCards.clear();
        if (nativeFooterSlot != null) {
            nativeFooterSlot.removeAllViews();
            nativeFooterSlot.setVisibility(View.GONE);
        }
    }

    private void initializeAdConsent() {
        consentInformation = UserMessagingPlatform.getConsentInformation(this);
        ConsentRequestParameters params = new ConsentRequestParameters.Builder().build();
        consentInformation.requestConsentInfoUpdate(
                this,
                params,
                () -> UserMessagingPlatform.loadAndShowConsentFormIfRequired(this, formError -> {
                    if (formError != null) {
                        Log.w("DDCompressorAds", "Consent form: " + formError.getMessage());
                    }
                    updateAdPrivacyButton();
                    if (consentInformation.canRequestAds()) initializeMobileAdsSdk();
                }),
                requestError -> {
                    Log.w("DDCompressorAds", "Consent info: " + requestError.getMessage());
                    updateAdPrivacyButton();
                    if (consentInformation.canRequestAds()) initializeMobileAdsSdk();
                });
    }

    private void updateAdPrivacyButton() {
        runOnUiThread(() -> {
            if (adPrivacyButton == null || consentInformation == null) return;
            boolean required = consentInformation.getPrivacyOptionsRequirementStatus()
                    == ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED;
            adPrivacyButton.setVisibility(required ? View.VISIBLE : View.GONE);
        });
    }

    private void showAdPrivacyOptions() {
        UserMessagingPlatform.showPrivacyOptionsForm(this, formError -> {
            if (formError != null) {
                Log.w("DDCompressorAds", "Privacy options form: " + formError.getMessage());
            }
            updateAdPrivacyButton();
            if (consentInformation != null && consentInformation.canRequestAds()) {
                initializeMobileAdsSdk();
            }
        });
    }

    private void initializeMobileAdsSdk() {
        if (adsSdkReady || isFinishing()) return;
        MobileAds.initialize(this, initializationStatus -> runOnUiThread(() -> {
            adsSdkReady = true;
            loadBannerAds();
            loadInterstitialAd();
            loadRewardedAd();
            loadAppOpenAd();
            refreshAdFreeUi();
            if (!isAdFreeActive()) loadNativeAdAtFooter();
        }));
    }

    private void loadBannerAds() {
        if (!adsSdkReady || consentInformation == null || !consentInformation.canRequestAds()
                || isFinishing()) return;
        if (topBannerAdView == null) loadBannerAd(true);
        if (bannerAdView == null) loadBannerAd(false);
    }

    private void loadBannerAd(boolean top) {
        if (!adsSdkReady || consentInformation == null || !consentInformation.canRequestAds()
                || isFinishing()) return;
        FrameLayout container = top ? topAdContainer : adContainer;
        if (container == null) return;

        AdView old = top ? topBannerAdView : bannerAdView;
        if (old != null) old.destroy();
        container.removeAllViews();

        int widthDp = (int) (getResources().getDisplayMetrics().widthPixels
                / getResources().getDisplayMetrics().density);
        AdSize adSize = AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(this, widthDp);
        AdView view = new AdView(this);
        if (top) topBannerAdView = view; else bannerAdView = view;
        view.setAdUnitId(bannerAdUnitId());
        view.setAdSize(adSize);
        container.addView(view, new FrameLayout.LayoutParams(-1, adSize.getHeightInPixels(this), Gravity.CENTER));

        view.setAdListener(new AdListener() {
            @Override public void onAdLoaded() {
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    if (top ? topBannerAdView != view : bannerAdView != view) return;
                    container.setVisibility(View.VISIBLE);
                    updateBannerLayoutPadding();
                });
            }
            @Override public void onAdFailedToLoad(LoadAdError error) {
                Log.w("DDCompressorAds", (top ? "Top banner" : "Bottom banner") + " failed: " + error.getMessage());
                runOnUiThread(() -> {
                    if (top ? topBannerAdView != view : bannerAdView != view) return;
                    container.setVisibility(View.GONE);
                    if (top) topBannerAdView = null; else bannerAdView = null;
                    container.removeAllViews();
                    view.destroy();
                    updateBannerLayoutPadding();
                });
            }
        });
        view.loadAd(new AdRequest.Builder().build());
    }

    private void updateBannerLayoutPadding() {
        int topHeight = topBannerAdView != null && topAdContainer != null
                && topAdContainer.getVisibility() == View.VISIBLE
                ? topBannerAdView.getAdSize().getHeightInPixels(this) : 0;
        int bottomHeight = bannerAdView != null && adContainer != null
                && adContainer.getVisibility() == View.VISIBLE
                ? bannerAdView.getAdSize().getHeightInPixels(this) : 0;
        if (mainScroll != null) {
            mainScroll.setPadding(mainScroll.getPaddingLeft(),
                    statusBarInsetPx + topHeight + (topHeight > 0 ? dp(20) : dp(8)),
                    mainScroll.getPaddingRight(),
                    bottomHeight + navigationBarInsetPx + dp(16));
        }
    }

    private void loadInterstitialAd() {
        if (!adsSdkReady || consentInformation == null || !consentInformation.canRequestAds()
                || isFinishing() || isAdFreeActive() || interstitialAd != null) return;

        InterstitialAd.load(this, interstitialAdUnitId(), new AdRequest.Builder().build(),
                new InterstitialAdLoadCallback() {
                    @Override public void onAdLoaded(InterstitialAd ad) {
                        interstitialAd = ad;
                    }

                    @Override public void onAdFailedToLoad(LoadAdError error) {
                        interstitialAd = null;
                        Log.w("DDCompressorAds", "Interstitial failed: " + error.getMessage());
                    }
                });
    }

    private void recordSuccessfulCompressionForAds(Item item) {
        if (!adsSdkReady || consentInformation == null || !consentInformation.canRequestAds()
                || isAdFreeActive()) return;
        completedCompressionCountForAds++;
        completedCompressionResultsForNativeAds++;
        if (completedCompressionResultsForNativeAds % NATIVE_AD_INTERVAL == 0) {
            loadNativeAdAfter(item);
        }
        // Never interrupt a running batch: just mark the ad as due; it is shown when the batch ends.
        if (completedCompressionCountForAds >= interstitialThreshold) interstitialDue = true;
    }

    /**
     * Shows an interstitial only at natural pauses (batch finished, file saved) -
     * never while compressing, never right after launch, never twice within the cooldown.
     * @param allowRandom also allow the occasional random interstitial
     */
    private void maybeShowInterstitial(boolean allowRandom) {
        if (!adsSdkReady || consentInformation == null || !consentInformation.canRequestAds()
                || isAdFreeActive() || isFinishing() || !activityResumed
                || showingFullScreenAd || compressionRunning) return;
        long now = SystemClock.elapsedRealtime();
        if (lastInterstitialShownMs != 0 && now - lastInterstitialShownMs < INTERSTITIAL_COOLDOWN_MS) return;
        boolean randomHit = allowRandom && !interstitialDue
                && now - appStartMs > RANDOM_AD_STARTUP_GRACE_MS
                && adRandom.nextDouble() < RANDOM_INTERSTITIAL_CHANCE;
        if (!interstitialDue && !randomHit) return;
        if (interstitialAd == null) {
            loadInterstitialAd(); // stays due, will be tried again at the next pause
            return;
        }
        InterstitialAd adToShow = interstitialAd;
        interstitialAd = null;
        interstitialDue = false;
        completedCompressionCountForAds = 0;
        interstitialThreshold = INTERSTITIAL_MIN_EVERY
                + adRandom.nextInt(INTERSTITIAL_MAX_EVERY - INTERSTITIAL_MIN_EVERY + 1);
        showingFullScreenAd = true;
        lastInterstitialShownMs = now;
        adToShow.setFullScreenContentCallback(new FullScreenContentCallback() {
            @Override public void onAdDismissedFullScreenContent() {
                showingFullScreenAd = false;
                lastInterstitialShownMs = SystemClock.elapsedRealtime();
                loadInterstitialAd();
            }
            @Override public void onAdFailedToShowFullScreenContent(AdError error) {
                showingFullScreenAd = false;
                Log.w("DDCompressorAds", "Interstitial show failed: " + error.getMessage());
                loadInterstitialAd();
            }
        });
        adToShow.show(MainActivity.this);
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        mainScroll = scroll;
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(28), dp(16), dp(22));
        root.setBackgroundColor(Color.rgb(16,18,20));
        scroll.addView(root);

        LinearLayout bar = row();
        TextView brand = text("DD Compressor", 19, Color.WHITE);
        brand.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        TextView privacy = text("LOCAL • PRIVATE", 10, Color.rgb(98,184,165));
        privacy.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        bar.addView(brand, new LinearLayout.LayoutParams(0, dp(48), 1));
        bar.addView(privacy, new LinearLayout.LayoutParams(-2, dp(48)));
        root.addView(bar);

        TextView title = text("Compress without uploading.", 27, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        root.addView(title, margin(0, 12, 0, 0));

        TextView sub = text("Native Android processing. Your files stay on this phone.", 12.5f, Color.rgb(150,157,164));
        root.addView(sub, margin(0,4,0,16));

        Button pick = button("＋  Select files", Color.rgb(227,162,74), Color.rgb(42,28,8));
        pick.setOnClickListener(v -> openPicker());
        root.addView(pick, new LinearLayout.LayoutParams(-1, dp(52)));

        TextView supported = text("Images  •  Video  •  Audio  •  PDF  •  Other files", 10, Color.rgb(112,120,128));
        supported.setGravity(Gravity.CENTER);
        root.addView(supported, margin(0,8,0,18));

        TextView selected = text("SELECTED FILES", 9.5f, Color.rgb(126,134,142));
        selected.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        root.addView(selected, margin(2,0,0,7));

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list);

        compressButton = button("Compress selected files", Color.rgb(227,162,74), Color.rgb(42,28,8));
        compressButton.setEnabled(false);
        compressButton.setAlpha(.45f);
        compressButton.setOnClickListener(v -> compressAll());
        root.addView(compressButton, margin(0,12,0,0));

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setVisibility(View.GONE);
        root.addView(progress, margin(0,12,0,0));

        status = text("Choose an output format and target size for each file.", 11, Color.rgb(126,134,142));
        root.addView(status, margin(0,8,0,12));

        LinearLayout info = card();
        TextView infoT = text("QUALITY FIRST • LOCAL PROCESSING", 10, Color.rgb(227,162,74));
        infoT.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        info.addView(infoT);
        info.addView(text("Each file has its own output format and target size. The native engine keeps the highest practical quality while trying to reach your selected target.", 10.5f, Color.rgb(154,161,168)));

        Button adFreeBtn = button("Watch an ad • 30 min Banner Only", Color.rgb(227,162,74), Color.rgb(42,28,8));
        adFreeBtn.setOnClickListener(v -> showRewardedAdForAdFree());
        info.addView(adFreeBtn, margin(0,10,0,0));

        Button privacyBtn = button("Privacy Policy", Color.rgb(32,37,42), Color.rgb(235,238,241));
        privacyBtn.setOnClickListener(v -> openUrl("https://dd-tech-labs-hub.vercel.app/products/dd-compressor/privacy.html"));
        info.addView(privacyBtn, margin(0,10,0,0));

        adPrivacyButton = button("Ad privacy options", Color.rgb(32,37,42), Color.rgb(235,238,241));
        adPrivacyButton.setVisibility(View.GONE);
        adPrivacyButton.setOnClickListener(v -> showAdPrivacyOptions());
        info.addView(adPrivacyButton, margin(0,7,0,0));

        Button hubBtn = button("D.D. Tech Labs Hub", Color.rgb(32,37,42), Color.rgb(235,238,241));
        hubBtn.setOnClickListener(v -> openUrl("https://dd-tech-labs-hub.vercel.app/"));
        info.addView(hubBtn, margin(0,7,0,0));
        root.addView(info, margin(0,0,0,14));

        TextView footer = text("D.D. Tech Labs  •  DD Compressor", 10, Color.rgb(100,108,116));
        footer.setGravity(Gravity.CENTER);
        root.addView(footer);
        nativeFooterSlot = new LinearLayout(this);
        nativeFooterSlot.setOrientation(LinearLayout.VERTICAL);
        nativeFooterSlot.setVisibility(View.GONE);
        root.addView(nativeFooterSlot, margin(0,12,0,0));

        FrameLayout screen = new FrameLayout(this);
        screen.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        topAdContainer = new FrameLayout(this);
        topAdContainer.setBackgroundColor(Color.rgb(16,18,20));
        topAdContainer.setVisibility(View.GONE);
        FrameLayout.LayoutParams topParams = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        screen.addView(topAdContainer, topParams);
        adContainer = new FrameLayout(this);
        adContainer.setBackgroundColor(Color.rgb(16,18,20));
        adContainer.setVisibility(View.GONE);
        FrameLayout.LayoutParams adParams = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        screen.addView(adContainer, adParams);
        // Android 15+ edge-to-edge can place anchored banners behind the navigation bar.
        // Keep the banner above system navigation and reserve enough scroll space for it.
        screen.setOnApplyWindowInsetsListener((view, insets) -> {
            statusBarInsetPx = insets.getSystemWindowInsetTop();
            navigationBarInsetPx = insets.getSystemWindowInsetBottom();
            FrameLayout.LayoutParams topParamsNow = (FrameLayout.LayoutParams) topAdContainer.getLayoutParams();
            if (topParamsNow.topMargin != statusBarInsetPx) {
                topParamsNow.topMargin = statusBarInsetPx;
                topAdContainer.setLayoutParams(topParamsNow);
            }
            FrameLayout.LayoutParams bottomParams = (FrameLayout.LayoutParams) adContainer.getLayoutParams();
            if (bottomParams.bottomMargin != navigationBarInsetPx) {
                bottomParams.bottomMargin = navigationBarInsetPx;
                adContainer.setLayoutParams(bottomParams);
            }
            updateBannerLayoutPadding();
            return insets;
        });
        setContentView(screen);
        screen.requestApplyInsets();
    }

    private void openPicker() {
        suppressNextBackgroundCount = true;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, PICK);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK) suppressNextBackgroundCount = false;
        if (requestCode != PICK || resultCode != RESULT_OK || data == null) return;
        ClipData cd = data.getClipData();
        if (cd != null) {
            for (int i=0; i<cd.getItemCount(); i++) addUri(cd.getItemAt(i).getUri());
        } else if (data.getData() != null) {
            addUri(data.getData());
        }
    }

    private void addUri(Uri uri) {
        for (Item i : items) if (i.uri.equals(uri)) return;
        try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}

        String name = FileUtils.displayName(this, uri);
        long size = FileUtils.size(this, uri);
        String mime = FileUtils.mime(this, uri, name);
        Item item = new Item(uri, name, size, mime);
        items.add(item);
        addCard(item);
        updateButton();
    }

    private void addCard(Item item) {
        LinearLayout card = card();

        LinearLayout header = row();
        FrameLayout preview = createPreview(64, item.mime, item.name, item.uri, null,
                () -> openFile(item.uri, item.mime, item.name));
        LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(dp(64), dp(64));
        previewParams.setMargins(0, 0, dp(12), 0);
        header.addView(preview, previewParams);

        LinearLayout fileInfo = new LinearLayout(this);
        fileInfo.setOrientation(LinearLayout.VERTICAL);
        TextView name = text(item.name, 13.5f, Color.WHITE);
        name.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        fileInfo.addView(name);
        fileInfo.addView(text((item.size > 0 ? FileUtils.formatBytes(item.size) : "Unknown size") + "  •  " + item.category(),
                10.5f, Color.rgb(132,140,148)), margin(0,2,0,0));
        fileInfo.addView(text("Tap the preview to open", 9.5f, Color.rgb(98,184,165)), margin(0,3,0,0));
        header.addView(fileInfo, new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(header, margin(0,0,0,9));

        TextView formatLabel = text("OUTPUT FORMAT", 9, Color.rgb(126,134,142));
        formatLabel.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        card.addView(formatLabel);

        Spinner format = new Spinner(this);
        String[] options = item.formatOptions();
        ArrayAdapter<String> formatAdapter = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, options);
        format.setAdapter(formatAdapter);
        format.setSelection(0);
        format.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onNothingSelected(AdapterView<?> parent) {}
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                item.outputFormat = options[position];
            }
        });
        card.addView(format, new LinearLayout.LayoutParams(-1, dp(44)));

        TextView targetLabel = text("TARGET SIZE", 9, Color.rgb(126,134,142));
        targetLabel.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        card.addView(targetLabel, margin(0,7,0,0));

        LinearLayout sizeRow = row();
        EditText value = new EditText(this);
        value.setText("500");
        value.setTextColor(Color.WHITE);
        value.setTextSize(14);
        value.setSingleLine(true);
        value.setInputType(2|8192);
        Spinner unit = new Spinner(this);
        ArrayAdapter<String> units = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, new String[]{"KB","MB","GB"});
        unit.setAdapter(units);
        unit.setSelection(1);
        sizeRow.addView(value, new LinearLayout.LayoutParams(dp(110), dp(46)));
        sizeRow.addView(unit, new LinearLayout.LayoutParams(dp(92), dp(46)));
        sizeRow.addView(text("Highest quality practical within this target", 9.5f, Color.rgb(126,134,142)),
                new LinearLayout.LayoutParams(0, dp(46), 1));
        card.addView(sizeRow);

        Button remove = button("Remove", Color.rgb(32,37,42), Color.rgb(190,196,202));
        remove.setOnClickListener(v -> {
            if (compressionRunning) { toast("Please wait until compression finishes."); return; }
            discardResult(item);
            items.remove(item); list.removeView(card); updateButton();
        });
        card.addView(remove, margin(0,8,0,0));

        item.card = card;
        item.targetValue = value;
        item.targetUnit = unit;
        list.addView(card, margin(0,0,0,8));
    }

    private void updateButton() {
        compressButton.setEnabled(!items.isEmpty());
        compressButton.setAlpha(items.isEmpty() ? .45f : 1f);
    }

    private void compressAll() {
        if (items.isEmpty()) return;
        for (Item item : items) {
            item.targetBytes = parseTarget(item);
            if (item.targetBytes <= 0) { toast("Enter a valid target size for: " + item.name); return; }
        }
        // Never require an ad to compress files. The separate Watch-an-ad button is opt-in.
        startCompressionBatch();
    }

    private void startCompressionBatch() {
        if (items.isEmpty() || compressionRunning) return;
        compressionRunning = true;
        // Re-compressing replaces the old results: delete their files instead of letting them pile up.
        for (Item it : items) discardResult(it);
        final ArrayList<Item> batchItems = new ArrayList<>(items);
        final int batchFileCount = batchItems.size();
        compressButton.setEnabled(false);
        progress.setVisibility(View.VISIBLE);
        progress.setProgress(0);

        executor.execute(() -> {
            FileUtils.clearTemp(getApplicationContext(), null); // start every batch with an empty cache
            int done = 0;
            int successfulFiles = 0;
            for (Item item : batchItems) {
                int index = ++done;
                main.post(() -> {
                    status.setText("Compressing " + index + " of " + items.size() + ": " + item.name);
                    progress.setProgress((index-1)*100/items.size());
                });
                try {
                    NativeResult result = NativeCompressor.compress(
                            this, item.uri, item.name, item.mime, item.size, item.targetBytes, item.outputFormat,
                            (pct,msg) -> main.post(() -> {
                                status.setText(msg);
                                progress.setProgress(Math.min(99, (int)((index-1)*100.0/items.size()+pct/items.size())));
                            }));
                    item.result = result;
                    successfulFiles++;
                    main.post(() -> showResult(item));
                } catch (Exception e) {
                    main.post(() -> toast("Failed: " + item.name + " — " + e.getMessage()));
                }
                main.post(() -> progress.setProgress(index*100/items.size()));
            }
            final int completedSuccessfully = successfulFiles;
            main.post(() -> {
                compressionRunning = false;
                compressButton.setEnabled(true);
                progress.setVisibility(View.GONE);
                status.setText("Done. Tap Save to store files in Downloads / DD Compressor.");
                main.postDelayed(() -> maybeShowInterstitial(true), 700);
                if (batchFileCount >= LARGE_BATCH_MIN_FILES && completedSuccessfully >= LARGE_BATCH_MIN_FILES) {
                    completedLargeBatchCount++;
                    getSharedPreferences(AD_PREFS, MODE_PRIVATE).edit()
                            .putInt("large_batch_count", completedLargeBatchCount).apply();
                    if (completedLargeBatchCount >= LARGE_BATCHES_FOR_REWARD) {
                        completedLargeBatchCount = 0;
                        getSharedPreferences(AD_PREFS, MODE_PRIVATE).edit()
                                .putInt("large_batch_count", 0).apply();
                        grantAdFreePass("four-large-batches");
                    }
                }
            });
        });
    }

    private void showResult(Item item) {
        if (item.card == null || item.result == null) return;
        recordSuccessfulCompressionForAds(item);
        final NativeResult r = item.result;
        if (item.resultView != null) item.card.removeView(item.resultView);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = row();
        FrameLayout preview = createPreview(56, r.mime, r.outputName, r.originalUri, r.output, () -> openResult(r));
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(dp(56), dp(56));
        pp.setMargins(0, 0, dp(12), 0);
        top.addView(preview, pp);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView t = text(r.originalKept
                ? "Original kept • " + FileUtils.formatBytes(r.size)
                : FileUtils.formatBytes(r.size) + " • " + r.detail,
                10.5f, r.originalKept ? Color.rgb(227,162,74) : Color.rgb(98,184,165));
        info.addView(t);
        if (r.originalKept) info.addView(text(r.detail, 9.5f, Color.rgb(132,140,148)), margin(0,2,0,0));
        info.addView(text("Tap the preview to open", 9.5f, Color.rgb(126,134,142)), margin(0,2,0,0));
        top.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        box.addView(top);

        LinearLayout actions = row();
        Button save = button("Save", Color.rgb(32,37,42), Color.WHITE);
        save.setOnClickListener(v -> saveDirect(r));
        Button share = button("Share", Color.rgb(32,37,42), Color.WHITE);
        share.setOnClickListener(v -> share(r));
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(44), 1);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, dp(44), 1);
        lp2.setMargins(dp(8), 0, 0, 0);
        actions.addView(save, lp1);
        actions.addView(share, lp2);
        box.addView(actions, margin(0,8,0,0));

        item.resultView = box;
        item.card.addView(box, margin(0,10,0,0));
    }

    /** Square preview that opens the file when tapped. Thumbnails stay in memory only. */
    private FrameLayout createPreview(int sizeDp, String mime, String name, Uri uri, File file, Runnable onClick) {
        FrameLayout box = new FrameLayout(this);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(Color.rgb(32,37,42));
        bg.setCornerRadius(dp(10));
        box.setBackground(bg);
        final int radius = dp(10);
        box.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
            }
        });
        box.setClipToOutline(true);

        final ImageView image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        box.addView(image, new FrameLayout.LayoutParams(-1, -1));

        final String kind = Thumbnails.kind(mime, name);
        final TextView badge = text(("video".equals(kind) ? "▶ " : "") + Thumbnails.badge(mime, name), 10, Color.rgb(154,161,168));
        badge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        badge.setGravity(Gravity.CENTER);
        box.addView(badge, new FrameLayout.LayoutParams(-1, -1));

        final TextView play = text("▶", 15, Color.WHITE);
        play.setShadowLayer(6, 0, 0, Color.BLACK);
        play.setGravity(Gravity.CENTER);
        play.setVisibility(View.GONE);
        box.addView(play, new FrameLayout.LayoutParams(-1, -1));

        box.setContentDescription("Open " + name);
        box.setClickable(true);
        box.setOnClickListener(v -> onClick.run());

        final int px = dp(sizeDp) * 2;
        thumbExecutor.execute(() -> {
            Bitmap bmp = Thumbnails.load(getApplicationContext(), uri, file, mime, name, px);
            if (bmp == null) return;
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                image.setImageBitmap(bmp);
                badge.setVisibility(View.GONE);
                if ("video".equals(kind)) play.setVisibility(View.VISIBLE);
            });
        });
        return box;
    }

    private void openResult(NativeResult r) {
        try {
            Uri uri = r.output != null
                    ? FileProvider.getUriForFile(this, "com.darshan.compresser.fileprovider", r.output)
                    : r.originalUri;
            openFile(uri, r.mime, r.outputName);
        } catch (Exception e) { toast("Could not open file: " + e.getMessage()); }
    }

    private void openFile(Uri uri, String mime, String name) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, FileUtils.viewMime(mime, name));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            suppressNextBackgroundCount = true; // opening a viewer must not count towards app-open ads
            startActivity(i);
        } catch (ActivityNotFoundException e) {
            suppressNextBackgroundCount = false;
            toast("No app found that can open this file type.");
        } catch (Exception e) {
            suppressNextBackgroundCount = false;
            toast("Could not open file: " + e.getMessage());
        }
    }

    /** Removes a result's view and deletes every cache file that belongs to it. */
    private void discardResult(Item item) {
        if (item.resultView != null && item.card != null) item.card.removeView(item.resultView);
        item.resultView = null;
        if (item.result != null) {
            FileUtils.deleteQuietly(item.result.output);
            FileUtils.deleteQuietly(item.result.stagedCopy);
            item.result = null;
        }
    }

    private void saveDirect(NativeResult result) {
        executor.execute(() -> {
            Uri created = null;
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, result.outputName);
                values.put(MediaStore.Downloads.MIME_TYPE, FileUtils.viewMime(result.mime, result.outputName));
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DD Compressor");
                created = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (created == null) throw new IOException("Android could not create the Downloads file.");
                InputStream rawIn = result.output != null
                        ? new FileInputStream(result.output)
                        : getContentResolver().openInputStream(result.originalUri);
                OutputStream rawOut = getContentResolver().openOutputStream(created);
                if (rawIn == null || rawOut == null) {
                    if (rawIn != null) rawIn.close();
                    if (rawOut != null) rawOut.close();
                    throw new IOException("Could not open the file for saving.");
                }
                try (InputStream in = new BufferedInputStream(rawIn);
                     OutputStream out = new BufferedOutputStream(rawOut)) {
                    byte[] b = new byte[128*1024];
                    int n;
                    while ((n = in.read(b)) >= 0) out.write(b,0,n);
                }
                main.post(() -> {
                    toast("Saved to Downloads / DD Compressor");
                    main.postDelayed(() -> maybeShowInterstitial(true), 600);
                });
            } catch (Exception e) {
                if (created != null) { try { getContentResolver().delete(created, null, null); } catch (Exception ignored) {} }
                main.post(() -> toast("Could not save: " + e.getMessage()));
            }
        });
    }

    private void share(NativeResult result) {
        if (result.output != null) { shareFile(result.output, result.mime, result.outputName); return; }
        // Original kept: it was never copied. Stage a copy only now, only for sharing.
        if (result.stagedCopy != null && result.stagedCopy.exists()) {
            shareFile(result.stagedCopy, result.mime, result.outputName);
            return;
        }
        toast("Preparing file…");
        executor.execute(() -> {
            try {
                File copy = FileUtils.newTemp(this, "share_", extOf(result.outputName));
                FileUtils.copy(this, result.originalUri, copy);
                result.stagedCopy = copy;
                main.post(() -> shareFile(copy, result.mime, result.outputName));
            } catch (Exception e) { main.post(() -> toast("Could not share: " + e.getMessage())); }
        });
    }

    private void shareFile(File file, String mime, String name) {
        try {
            Uri uri = FileProvider.getUriForFile(this, "com.darshan.compresser.fileprovider", file);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType(FileUtils.viewMime(mime, name));
            i.putExtra(Intent.EXTRA_STREAM, uri);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            suppressNextBackgroundCount = true;
            startActivity(Intent.createChooser(i, "Share compressed file"));
        } catch (Exception e) { suppressNextBackgroundCount = false; toast("Could not share: " + e.getMessage()); }
    }

    private static String extOf(String n) { int i = n.lastIndexOf('.'); return i > 0 ? n.substring(i) : ".bin"; }

    private void handleIncoming(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            Parcelable parcelable = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (parcelable instanceof Uri) addUri((Uri) parcelable);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<? extends Parcelable> sharedItems = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (sharedItems != null) for (Parcelable parcelable : sharedItems)
                if (parcelable instanceof Uri) addUri((Uri) parcelable);
        }
    }

    private long parseTarget(Item item) {
        try {
            double n = Double.parseDouble(item.targetValue.getText().toString().trim());
            int pos = item.targetUnit.getSelectedItemPosition();
            double mult = pos == 0 ? 1024 : pos == 1 ? 1024*1024 : 1024d*1024*1024;
            return (long)Math.max(1, n * mult);
        } catch (Exception e) { return -1; }
    }

    private void openUrl(String u) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(u))); }
        catch (Exception e) { toast("Could not open link."); }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    private TextView text(String s,float size,int color) {
        TextView t=new TextView(this); t.setText(s); t.setTextSize(size); t.setTextColor(color);
        t.setGravity(Gravity.CENTER_VERTICAL); return t;
    }

    private Button button(String s,int bg,int fg) {
        Button b=new Button(this); b.setText(s); b.setTextSize(13); b.setTextColor(fg); b.setAllCaps(false);
        android.graphics.drawable.GradientDrawable g=new android.graphics.drawable.GradientDrawable();
        g.setColor(bg); g.setCornerRadius(dp(12)); b.setBackground(g); b.setPadding(dp(8),0,dp(8),0); return b;
    }

    private LinearLayout row(){LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.HORIZONTAL);l.setGravity(Gravity.CENTER_VERTICAL);return l;}

    private LinearLayout card(){
        LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(12),dp(11),dp(12),dp(11));
        android.graphics.drawable.GradientDrawable g=new android.graphics.drawable.GradientDrawable();
        g.setColor(Color.rgb(24,27,31));g.setCornerRadius(dp(14));g.setStroke(dp(1),Color.rgb(43,48,54));
        l.setBackground(g);return l;
    }

    private LinearLayout.LayoutParams margin(int l,int t,int r,int b){
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.setMargins(dp(l),dp(t),dp(r),dp(b));return p;
    }

    private int dp(int v){return Math.round(v*getResources().getDisplayMetrics().density);}

    static final class Item {
        final Uri uri; final String name; final long size; final String mime;
        LinearLayout card; LinearLayout resultView; NativeResult result;
        EditText targetValue; Spinner targetUnit;
        String outputFormat = "Same as original"; long targetBytes;
        Item(Uri u,String n,long s,String m){uri=u;name=n;size=s;mime=m;}
        String category(){
            if(mime.startsWith("image/"))return"Image";
            if(mime.startsWith("video/"))return"Video";
            if(mime.startsWith("audio/"))return"Audio";
            if("application/pdf".equals(mime))return"PDF";
            return"Other";
        }
        String[] formatOptions(){
            if(mime.startsWith("image/")) return new String[]{"Same as original","JPEG","WebP","PNG"};
            if(mime.startsWith("video/")) return new String[]{"MP4"};
            if(mime.startsWith("audio/")) return new String[]{"M4A (AAC)"};
            if("application/pdf".equals(mime)) return new String[]{"PDF"};
            return new String[]{"GZIP (.gz)"};
        }
    }

    public static final class NativeResult {
        final File output;          // null when the original was kept (no cache copy is made)
        final Uri originalUri;      // set when the original was kept
        final long size; final String outputName; final String mime; final String detail; final boolean originalKept;
        volatile File stagedCopy;   // only created if the user shares an untouched original
        NativeResult(File f,String n,String m,String d,boolean o){ this(f,null,f==null?0:f.length(),n,m,d,o); }
        NativeResult(File f,Uri src,long s,String n,String m,String d,boolean o){
            output=f;originalUri=src;size=s;outputName=n;mime=m;detail=d;originalKept=o;
        }
    }
}
