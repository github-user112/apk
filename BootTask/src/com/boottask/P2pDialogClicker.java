package com.boottask;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * v1.6.30 直连免打扰：**无障碍自动点掉 P2P 配对弹窗**（取代 v1.6.29 那套假的隐藏 API 方案）。
 *
 * <p>为什么必须走无障碍：v1.6.29 假设 framework 有
 * {@code WIFI_P2P_CONNECTION_REQUESTED} 广播 + 隐藏方法
 * {@code WifiP2pManager.requestGroupInfo(WifiP2pDevice)}。从 android-all 4.4 全量 jar
 * （含 @hide）逐项复核，**三者全不存在**：P2P 只有 6 个标准 action；
 * {@code requestGroupInfo} 只有查组信息的 {@code (Channel, GroupInfoListener)} 签名；
 * EXTRA 键真值是 {@code wifiP2pDevice}。那套组合来自博客，未经验证，功能静默无效。
 * 4.4 上唯一能拿到「弹窗出现了」的合法途径就是无障碍——系统弹窗也在可访问性树里。
 *
 * <p>做法：收到 {@link AccessibilityEvent#TYPE_WINDOW_STATE_CHANGED} /
 * {@TYPE_WINDOW_CONTENT_CHANGED} → {@link #getRootInActiveWindow()} 取树 →
 * 遍历节点，命中「确定/允许/连接/OK…」这类**同意类按钮**且窗口里出现
 * **P2P 场景特征文本**时，{@code performAction(ACTION_CLICK)}。
 *
 * <p>安全纪律（无障碍能点任何界面，误点代价很大）：
 * ① 只在开关打开时动作；**不碰自己的窗口**（包名相同直接放行）；
 * ② 必须同时看到 P2P 场景特征文本才点。拒绝类文案（取消/拒绝）**不构成放弃理由**——
 *    配对弹窗本来就是「允许/拒绝」双按钮，那正是本服务要自动点「允许」的场景；
 *    拒绝词只用于修正同意按钮判定（isAcceptText 里排掉「不允许连接」这种）。
 *    v1.6.30 原版把拒绝词当整窗放弃条件，带「取消」的弹窗永远点不了，已修（v1.6.31）；
 * ③ 同意按钮判定是「排除优先 + 短文本精确匹配」，"不允许连接" 不会因为含"允许"被点；
 * ④ 冷却 3 秒防连点；高频日志（无特征跳过/冷却）10 秒节流防刷爆诊断日志；
 * ⑤ 全程落日志（含为什么没点），不抛异常——回调里抛异常会让系统禁用本服务。
 *
 * <p>4.4 适配：{@code AccessibilityEvent.getText()/getSource()/getClassName()}
 * 在 stub 里声明在父类 {@code AccessibilityRecord} 上，直接引用容易踩编译坑，
 * 所以本类一律不碰 event 上的这些方法，只用 {@code getRootInActiveWindow()} 重新取树。
 */
public class P2pDialogClicker extends AccessibilityService {

    /**
     * 同意类按钮文案（中英都覆盖，车机 ROM 文案不统一）。
     * 分两层：优先匹配 A 组（明确同意 + 有语义，长度 2~6），其次 B 组（短词、通用）。
     * 长度上限从 v1.6.30 的 8 放宽到 12——部分 ROM 会出"始终允许此设备连接"这类 10 字按钮。
     */
    private static final String[] ACCEPT_A = {
            "允许", "允许连接", "始终允许", "允许所有请求", "接受", "接受并连接",
            "同意", "配对", "连接请求",
            "Allow", "Accept", "Connect", "Pair", "Agree"
    };
    /** 通用同意词（可能被非 P2P 弹窗滥用，仅在 scene 特征强时才敢点）。 */
    private static final String[] ACCEPT_B = {
            "确定", "好", "是", "继续", "确认", "应用", "知道了",
            "OK", "Yes", "Continue"
    };
    /** 拒绝类文案——命中即从 ACCEPT_A/B 里剔除，防止"不允许"被当成"允许"点。 */
    private static final String[] REJECT_TEXT = {
            "拒绝", "取消", "否认", "不同意", "稍后", "忽略", "不允许", "不要",
            "Cancel", "Deny", "Reject", "Later", "Ignore", "Disallow", "No"
    };
    /**
     * P2P 场景特征文本（分层）：
     * L1 = 明确 P2P 场景词（命中即可放心点 ACCEPT_B）
     * L2 = 模糊词（必须命中 ACCEPT_A 才敢点，防止设置页的"已连接"等）
     */
    private static final String[] SCENE_L1 = {
            "配对请求", "连接请求", "直连", "WiFi Direct", "wifi direct",
            "P2P 连接", "P2P请求", "P2P配对", "允许连接", "请求连接",
            "CarLife", "carlife", "EasyConnect", "easyconnect",
            "pairing request", "Pairing Request"
    };
    /** 弱特征：命中后只允许 ACCEPT_A 按钮（同意类 + 有语义），不敢动 ACCEPT_B（"确定" 太泛）。 */
    private static final String[] SCENE_L2 = {
            "配对", "连接", "加入", "P2P", "p2p", "WiFi", "wifi",
            "请求", "request"
    };

    private static final long COOLDOWN_MS = 3000L;

    /** 冷却时间戳：同一服务实例内，避免同一个弹窗被连点。 */
    private long lastClickAt;
    /** 最近一次扫描结果，供主界面显示（跨进程用 static）。 */
    private static volatile P2pDialogClicker sInst;

    // ------------------------------------------------------------------ 生命周期

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInst = this;
        P2pAutoAccept.noteServiceState(this, true);
    }

    @Override
    public void onDestroy() {
        if (sInst == this) {
            sInst = null;
        }
        P2pAutoAccept.noteServiceState(this, false);
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        try {
            if (!P2pAutoAccept.isEnabled(this)) {
                return;
            }
            int type = event == null ? 0 : event.getEventType();
            // 只扫「窗口出现」和「窗口内容变化」两类，其余不碰（省电 + 防误点）
            if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                return;
            }
            String pkg = event == null ? null : String.valueOf(event.getPackageName());
            String cls = event == null ? null : String.valueOf(event.getClassName());
            scanOnce(pkg, cls);
        } catch (Throwable t) {
            // 回调里抛异常 = 系统可能直接禁用无障碍服务，必须吞掉
            BootDiagnostics.log(this, "P2pDialogClicker: handler crashed " + t);
        }
    }

    @Override
    public void onInterrupt() {
        BootDiagnostics.log(this, "P2pDialogClicker: interrupted（系统要求中断反馈）");
    }

    // ------------------------------------------------------------------ 核心

    /** 扫一次当前活动窗口并按需点击；主界面「立刻测试一次」也走这里。 */
    private void scanOnce(String winPkg, String winCls) {
        AccessibilityNodeInfo root = null;
        List<AccessibilityNodeInfo> nodes = new ArrayList<AccessibilityNodeInfo>();
        try {
            root = getRootInActiveWindow();
            if (root == null) {
                return;
            }
            collect(root, nodes);
            if (winPkg == null || winPkg.length() == 0) {
                winPkg = nodes.isEmpty() ? null : String.valueOf(nodes.get(0).getPackageName());
            }
            decide(nodes, winPkg, winCls);
        } catch (Throwable t) {
            BootDiagnostics.log(this, "P2pDialogClicker: scan failed " + t);
        } finally {
            // root 也在 nodes 里（collect 第一个 add），recycleAll 已回收——
            // 不要再 recycle 一次，4.4 上二次 recycle 会抛 IllegalStateException
            recycleAll(nodes);
        }
    }

    private void collect(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out) {
        try {
            if (node == null) {
                return;
            }
            out.add(node);
            int n = node.getChildCount();
            for (int i = 0; i < n; i++) {
                collect(node.getChild(i), out);
            }
        } catch (Throwable ignored) {
        }
    }

    private void recycleAll(List<AccessibilityNodeInfo> list) {
        for (int i = 0; i < list.size(); i++) {
            try {
                list.get(i).recycle();
            } catch (Throwable ignored) {
            }
        }
        list.clear();
    }

    /** 判定并在合适时点击；每条分支都落日志，方便事后看 boottask-logs.zip。 */
    private void decide(List<AccessibilityNodeInfo> nodes, String winPkg, String winCls) {
        if (nodes.isEmpty()) {
            return;
        }
        // 纪律①：不碰自己的设置窗口（防主界面里开开关的确认弹窗被自己点掉）
        // 但允许 P2pTestDialog（v1.6.37 测试入口）等非设置页的 boottask 窗口。
        if (winPkg != null && winPkg.equals(getPackageName()) && !isSelfWindowAllowed(winCls)) {
            return;
        }
        // v1.6.37：场景特征分层（L1=强特征 ACCEPT_B 也放行；L2=弱特征只许 ACCEPT_A）
        boolean sceneL1 = false;
        boolean sceneL2 = false;
        AccessibilityNodeInfo acceptA = null;   // 明确同意按钮（允许/接受/配对）
        AccessibilityNodeInfo acceptB = null;   // 通用同意按钮（确定/好/OK）
        String rejectSeen = null;
        for (int i = 0; i < nodes.size(); i++) {
            AccessibilityNodeInfo n = nodes.get(i);
            String text = textOf(n);
            if (text.length() == 0) {
                continue;
            }
            // 拒绝类文案只记录不放弃——P2P 弹窗本来就是"允许/拒绝"双按钮
            if (rejectSeen == null && containsAny(text, REJECT_TEXT)) {
                rejectSeen = brief(text);
            }
            if (!sceneL1 && containsAny(text, SCENE_L1)) {
                sceneL1 = true;
            }
            if (!sceneL2 && containsAny(text, SCENE_L2)) {
                sceneL2 = true;
            }
            // 同意按钮候选（clickable + enabled + 文本匹配）
            if (n.isClickable() && n.isEnabled()) {
                if (acceptA == null && isAcceptText(text, true)) {
                    acceptA = n;
                }
                if (acceptB == null && isAcceptText(text, false)) {
                    acceptB = n;
                }
            }
        }
        // 场景判定：L1 优先；L2 兜底（比如某些 ROM 只出"WiFi" + "连接请求"）
        boolean scene = sceneL1 || sceneL2;
        if (!scene) {
            logThrottled("P2pDialogClicker: 窗口无 P2P 特征，跳过（pkg=" + winPkg + "）");
            return;
        }
        // 按钮选择：L1 强特征 → A 或 B 都敢点；L2 弱特征 → 只敢点 A（"允许"类，不碰"确定"）
        AccessibilityNodeInfo target = null;
        if (sceneL1) {
            target = acceptA != null ? acceptA : acceptB;
        } else if (sceneL2) {
            target = acceptA;
        }
        if (target == null) {
            P2pAutoAccept.noteMiss(this);
            logThrottled("P2pDialogClicker: 有配对特征(L1=" + sceneL1 + ",L2=" + sceneL2
                    + ")但没找到合适的同意按钮（pkg=" + winPkg + "）");
            return;
        }
        // 纪律④：冷却
        long now = android.os.SystemClock.elapsedRealtime();
        if (lastClickAt != 0 && now - lastClickAt < COOLDOWN_MS) {
            logThrottled("P2pDialogClicker: 冷却中（距上次 "
                    + (now - lastClickAt) + "ms），本次不点");
            return;
        }
        String label = textOf(target);
        boolean ok;
        try {
            ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } catch (Throwable t) {
            ok = false;
            BootDiagnostics.log(this, "P2pDialogClicker: click 异常 " + t);
        }
        if (!ok) {
            // v1.6.37：降级——找可点击的父节点再点一次（部分 ROM Dialog 按钮的 clickable
            // 是父 View，子 Button 本身 clickable=false）
            AccessibilityNodeInfo parent = target.getParent();
            while (parent != null) {
                if (parent.isClickable() && parent.isEnabled()) {
                    try {
                        ok = parent.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    } catch (Throwable ignored) {
                    }
                    if (ok) {
                        break;
                    }
                }
                parent = parent.getParent();
            }
        }
        if (ok) {
            lastClickAt = now;
            P2pAutoAccept.noteClicked(this, label, winPkg);
            BootDiagnostics.log(this, "P2pDialogClicker: 已自动点「" + brief(label)
                    + "」（pkg=" + winPkg + "，scene=L1(" + sceneL1 + ")/L2(" + sceneL2
                    + ")，窗内见拒绝词：" + rejectSeen + "）");
        } else {
            P2pAutoAccept.noteMiss(this);
            logThrottled("P2pDialogClicker: click 返回 false（按钮不可点，pkg="
                    + winPkg + "）");
        }
    }

    /** 同 key 10 秒内只落一条，防高频事件刷爆诊断日志（v1.6.31）。 */
    private static String sLogKey = "";
    private static long sLogAt;

    private void logThrottled(String msg) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (msg.equals(sLogKey) && now - sLogAt < 10000L) {
            return;
        }
        sLogKey = msg;
        sLogAt = now;
        BootDiagnostics.log(this, msg);
    }

    // ------------------------------------------------------------------ 小工具

    /** 按钮文案：先 text，再 contentDescription（4.4 的 getContentDescription 可能为 null）。 */
    private static String textOf(AccessibilityNodeInfo n) {
        try {
            CharSequence t = n.getText();
            if (t != null && t.length() > 0) {
                return String.valueOf(t);
            }
        } catch (Throwable ignored) {
        }
        try {
            CharSequence d = n.getContentDescription();
            if (d != null && d.length() > 0) {
                return String.valueOf(d);
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /**
     * 同意按钮文案判定（v1.6.37 分层版）：
     * ① 先排掉含拒绝词的（"不允许连接" 不能因为含"允许"被点）；
     * ② 长度 1~12（放宽以覆盖 ROM 自定义的长按钮）；
     * ③ isAcceptA=true → 匹配 ACCEPT_A（明确同意词），否则匹配 ACCEPT_B（通用词）。
     */
    private static boolean isAcceptText(String text, boolean isAcceptA) {
        if (containsAny(text, REJECT_TEXT)) {
            return false;
        }
        String s = text.trim();
        if (s.length() == 0 || s.length() > 12) {
            return false;
        }
        String[] dict = isAcceptA ? ACCEPT_A : ACCEPT_B;
        for (int i = 0; i < dict.length; i++) {
            if (s.equalsIgnoreCase(dict[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAny(String text, String[] keys) {
        if (text == null) {
            return false;
        }
        for (int i = 0; i < keys.length; i++) {
            if (text.indexOf(keys[i]) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static String brief(String s) {
        return s.length() > 24 ? s.substring(0, 24) + "…" : s;
    }

    // ------------------------------------------------------------------ 自测入口

    /**
     * v1.6.37：自己窗口白名单（安全纪律①精细版）。
     * 默认跳过所有 com.boottask 包的窗口，但以下 Activity 允许被扫描。
     * （目前为空——主界面的工具箱/设置弹窗一律不碰，未来若加测试入口可在此追加。）
     */
    private static final String[] ALLOWED_SELF_ACTIVITIES = {
    };

    private static boolean isSelfWindowAllowed(String cls) {
        if (cls == null) {
            return false;
        }
        for (int i = 0; i < ALLOWED_SELF_ACTIVITIES.length; i++) {
            if (cls.equals(ALLOWED_SELF_ACTIVITIES[i])) {
                return true;
            }
        }
        return false;
    }

    /**
     * 主界面「立刻测试一次」：服务未启用时返回提示文案；
     * 已启用则立即扫一次当前窗口（用来验证文案规则是否匹配得上真实弹窗）。
     */
    public static String selfTest() {
        P2pDialogClicker s = sInst;
        if (s == null) {
            return "无障碍服务未启用，请先到「设置→辅助功能」里开启"
                    + "「开机任务·直连自动允许」";
        }
        s.scanOnce(null, null);
        return "已扫描当前窗口一次，结果见日志（P2pDialogClicker: ...）";
    }

    public static boolean isServiceRunning() {
        return sInst != null;
    }
}