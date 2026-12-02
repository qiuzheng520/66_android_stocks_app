package com.example.stocks.net;

import android.app.Activity;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.example.stocks.model.MarketCategory;
import com.example.stocks.model.MarketItem;
import com.example.stocks.utils.AppLog;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 行情数据仓库：缓存 + 限流 + WebView 渲染 + 子线程解析。
 *
 * 调用流程：
 * 1. 非强制刷新时先查 60s 内存缓存，命中直接回主线程；
 * 2. 未命中则过限流器，按最小间隔排队；
 * 3. 用 WebView 真实渲染列表页（网站已改为 JS 异步加载，且受 AWS WAF 保护），
 *    取出渲染后的表格 HTML；必要时弹窗让用户完成人机验证；
 * 4. 在单线程执行器中用 Jsoup 解析 HTML；
 * 5. 写入缓存，切回主线程通知 UI。
 */
public class QuoteRepository {

    private static final String TAG = "QuoteRepository";

    /** 数据回调（始终回主线程） */
    public interface DataCallback {
        /** @param fromCache 本次数据是否来自内存缓存 */
        void onSuccess(List<MarketItem> items, boolean fromCache);

        /** 网络异常 / 限流 / 解析失败 */
        void onError(String message);
    }

    private static volatile QuoteRepository instance;

    private final MemoryCache<List<MarketItem>> cache =
            new MemoryCache<>(MemoryCache.DEFAULT_TTL_MS, 8); // 60s 缓存，最多 8 个分类
    private final RateLimiter rateLimiter = new RateLimiter();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** 解析放到独立子线程执行，避免阻塞主线程 */
    private final ExecutorService parseExecutor = Executors.newSingleThreadExecutor();
    /** 每个分类当前正在加载的 WebView，用于页面销毁时取消 */
    private final Map<MarketCategory, WebViewHtmlLoader> activeLoaders = new HashMap<>();

    private QuoteRepository() {
    }

    public static QuoteRepository get() {
        if (instance == null) {
            synchronized (QuoteRepository.class) {
                if (instance == null) {
                    instance = new QuoteRepository();
                }
            }
        }
        return instance;
    }

    /**
     * 加载某个分类的行情。
     *
     * @param activity    用于创建 WebView / 弹人机验证；需为存活的 Activity
     * @param bypassCache true=下拉刷新强制走网络；false=优先使用 60s 缓存
     * @param callback    结果回调（主线程）
     */
    public void load(final Activity activity, final MarketCategory category,
                     boolean bypassCache, final DataCallback callback) {
        if (activity == null || category == null || callback == null) {
            return;
        }

        // 1) 缓存命中
        if (!bypassCache) {
            List<MarketItem> cached = cache.get(category.name());
            if (cached != null && !cached.isEmpty()) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        callback.onSuccess(cached, true);
                    }
                });
                return;
            }
        }

        // 2) 请求限流：不直接失败，而是排队等一会儿再发
        final long delay = rateLimiter.acquireDelayMs();
        if (delay > 0) {
            AppLog.i(TAG, "限流排队，" + delay + "ms 后请求 " + category);
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    doRequest(activity, category, callback);
                }
            }, delay);
            return;
        }

        doRequest(activity, category, callback);
    }

    /** 取消某个分类正在进行的加载（页面销毁时调用） */
    public void cancel(MarketCategory category) {
        if (category == null) {
            return;
        }
        WebViewHtmlLoader loader = activeLoaders.remove(category);
        if (loader != null) {
            loader.cancel();
        }
    }

    /** 用 WebView 渲染列表页，取回已渲染的表格 HTML 后到子线程解析 */
    private void doRequest(final Activity activity, final MarketCategory category,
                           final DataCallback callback) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (activity.isFinishing()
                        || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1
                        && activity.isDestroyed())) {
                    postError(callback, "页面已关闭");
                    return;
                }

                cancel(category);
                final WebViewHtmlLoader loader = new WebViewHtmlLoader(activity);
                activeLoaders.put(category, loader);
                AppLog.i(TAG, "开始渲染 " + category.getListUrl());

                loader.load(category.getListUrl(), new WebViewHtmlLoader.Callback() {
                    @Override
                    public void onSuccess(String html) {
                        activeLoaders.remove(category);
                        AppLog.i(TAG, "渲染完成 " + category + " 长度=" + html.length());

                        // 4) 子线程解析 HTML
                        parseExecutor.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    List<MarketItem> items = HtmlParser.parse(html, category);
                                    if (items.isEmpty()) {
                                        // 页面结构变了（改版）或返回了验证页
                                        AppLog.e(TAG, "解析失败 " + category);
                                        postError(callback, "解析失败，页面结构可能已改版");
                                        return;
                                    }
                                    cache.put(category.name(), items); // 5) 写入 60s 缓存
                                    mainHandler.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            callback.onSuccess(items, false);
                                        }
                                    });
                                } catch (Exception e) {
                                    AppLog.e(TAG, "数据处理异常 " + category, e);
                                    postError(callback, "数据处理异常：" + errMsg(e));
                                }
                            }
                        });
                    }

                    @Override
                    public void onError(String message) {
                        activeLoaders.remove(category);
                        AppLog.e(TAG, "加载失败 " + category + ": " + message);
                        postError(callback, message);
                    }
                });
            }
        });
    }

    /** 清空缓存，用于“全部刷新”之类场景 */
    public void clearCache() {
        cache.clear();
    }

    private void postError(final DataCallback callback, final String message) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                callback.onError(message);
            }
        });
    }

    private static String errMsg(Exception e) {
        String msg = e.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            return e.getClass().getSimpleName();
        }
        return msg;
    }
}
