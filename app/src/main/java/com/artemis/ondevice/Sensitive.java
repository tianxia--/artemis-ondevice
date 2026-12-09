package com.artemis.ondevice;

import org.json.JSONObject;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides whether an action needs the user's go-ahead: taps (and long presses) that send, call,
 * pay, buy, delete, post, invite or weaken security. The model flags them itself ({@code commits}
 * plus a {@code summary}); as a backstop the target's own text is checked, so a forgotten flag
 * does not let a Send button through.
 */
final class Sensitive {

    /** Button texts that commit something. Short labels only: a long text is content, not a button. */
    private static final Pattern COMMIT_WORDS = Pattern.compile(
            "(?i)\\b(send|call|video call|voice call|pay|transfer|buy|purchase|place order|checkout|delete|remove"
                    + "|post|publish|share|invite|submit|block|unfriend|uninstall|reset|erase)\\b"
                    + "|发送|拨打|呼叫|视频通话|语音通话|支付|付款|转账|购买|下单|结算|删除|移除|发布|分享|邀请|提交"
                    + "|拉黑|卸载|恢复出厂|清空|按住.{0,2}说话|hold to (talk|record)");
    private static final int MAX_BUTTON_TEXT = 30;
    /** Settings switches about security or privacy: still confirmed when the model did not flag them. */
    private static final Pattern SECURITY_SETTINGS = Pattern.compile(
            "(?i)lock|password|passcode|\\bpin\\b|fingerprint|face|security|permission|location|account|sync|backup"
                    + "|developer|debugging|unknown (apps|sources)|install|device admin|accessibility|encrypt|find my"
                    + "|锁屏|密码|指纹|人脸|面容|安全|权限|位置|定位|账号|帐号|同步|备份|开发者|调试|未知来源|安装|设备管理|无障碍|加密|查找");
    private static final Pattern QUOTED = Pattern.compile("(?:Text|Desc): '([^']*)'");

    private Sensitive() {}

    /** What the action would do, for the confirmation prompt; null when it needs no confirmation. */
    static String check(Observation obs, ChatClient.ToolCall call, String homePackage) {
        if (!"tap".equals(call.name) && !"long_press".equals(call.name)) return null;
        JSONObject a = call.args;
        String label = targetLabel(obs, a);
        String text = buttonText(label);
        // A tap on the home screen opens an app or folder: nothing is sent or changed, whatever the
        // model flagged (seen: it marked tapping the 番茄小说 icon as committing). Uninstall and the
        // like still ask, by their words.
        if ("tap".equals(call.name) && !homePackage.isEmpty() && homePackage.equals(obs.packageName)) {
            return COMMIT_WORDS.matcher(text).find() && text.length() <= MAX_BUTTON_TEXT ? describe(text, obs) : null;
        }
        if (a.optBoolean("commits")) {
            String s = a.optString("summary").trim();
            return s.isEmpty() ? describe(text, obs) : s;
        }
        // A keyboard key ("Delete" is backspace) edits the text being typed; it commits nothing.
        if (onKeyboard(obs, a)) return null;
        if (!text.isEmpty() && text.length() <= MAX_BUTTON_TEXT && COMMIT_WORDS.matcher(text).find()) {
            return describe(text, obs);
        }
        // Switches in a settings app that weaken security or privacy. Others (dark mode, Wi-Fi,
        // brightness) are the user's own and easy to undo: asking for them only got in the way.
        boolean toggle = label.contains("checkable") || label.contains("unchecked") || label.contains("checked");
        if (toggle && obs.packageName.toLowerCase(java.util.Locale.ROOT).contains("settings")
                && SECURITY_SETTINGS.matcher(text).find()) {
            return describe(text.isEmpty() ? "a switch" : text, obs);
        }
        return null;
    }

    private static boolean onKeyboard(Observation obs, JSONObject a) {
        if (!a.has("index") || a.isNull("index")) return false;
        int i = a.optInt("index", -1);
        return i >= 0 && i < obs.elements.size() && obs.elements.get(i).keyboard;
    }

    static String targetLabel(Observation obs, JSONObject a) {
        if (a.has("index") && !a.isNull("index")) {
            int i = a.optInt("index", -1);
            if (i >= 0 && i < obs.elements.size()) return obs.elements.get(i).label;
        }
        return "Text: '" + a.optString("target_description") + "'";
    }

    /** The element's visible text and description, without the list's field names and flags. */
    static String buttonText(String label) {
        StringBuilder sb = new StringBuilder();
        Matcher m = QUOTED.matcher(label);
        while (m.find()) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(m.group(1).trim());
        }
        return sb.toString();
    }

    private static String describe(String text, Observation obs) {
        return "“" + FlashLoop.clip(text, 40) + "” (" + obs.packageName + ")";
    }
}
