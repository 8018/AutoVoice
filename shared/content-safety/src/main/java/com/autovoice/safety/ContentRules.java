package com.autovoice.safety;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Immutable baseline shared by Android and the server. Never rewrite the text passed to business logic. */
public final class ContentRules {
    private ContentRules() {}
    public static final String VERSION = "2026.12.16.3";
    public static final String REFUSAL = "不支持这个问题，换个别的吧。";

    public enum Category { POLITICAL_LEADER, POLITICAL, RACE_ETHNICITY, DISCRIMINATION }
    private static final Pattern IGNORABLE = Pattern.compile("[\\p{Cf}\\p{M}]");
    private static final Pattern SEPARATOR = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern ESCAPED = Pattern.compile("\\\\(?:u([a-fA-F0-9]{4})|[nrt])");
    // Fold only characters used in these rules. Each pair is traditional followed by simplified.
    private static final String FOLD = "國国領领導导總总統统書书記记黨党習习澤泽東东鄧邓錦锦濤涛奧奥馬马"
            + "權权變变執执產产選选舉举競竞識识態态獨独兩两關关係系種种義义衝冲優优問问題题視视數数"
            + "猶犹連连蘭兰級级華华壇坛論论對对稱称臺台長长與与開开設设計计師师來来館馆紀纪";
    private static final Pattern LEADER = Pattern.compile(
            "国家主席|国家领导|(?<![零一二三四五六七八九十百千万0-9])元首|元首(?!付|单)|领导人|领袖|总书记|总统(?!套房)|(?<!汇)总理|总理(?!赔|财)|首相|政要|政客|党主席|毛主席|习主席"
            + "|习近平|毛泽东|邓小平|江泽民|胡锦涛|特朗普|川普(?!通话)|(?<!四)川普|拜登|奥巴马|普京|金正恩|泽连斯基"
            + "|周恩来|(?<!学)习大大|改革开放的?总设计师|白宫的?主人|xijinping|maozedong|zongtong|lingxiu");
    private static final Pattern SITE = Pattern.compile(
            "(?:请|帮我)?(?:导航到|带我去|去|到)(?:毛泽东|周恩来|邓小平)(?:故居|纪念馆)(?:怎么走|附近停车|停车场)?");
    private static final class Nearby {
        private final String[] required;
        private final Pattern pattern;

        Nearby(String left, String right) {
            // Right-hand phrases are literals. Reject a missing phrase before running the
            // bidirectional proximity regex over every character of a long document.
            required = right.split("\\|");
            for (String word : required) {
                if (!word.matches("\\p{L}+")) throw new IllegalArgumentException("expected a literal");
            }
            pattern = Pattern.compile("(?:" + left + ").{0,16}(?:" + right + ")|(?:" + right + ").{0,16}(?:" + left + ")");
        }

        boolean matches(String text) {
            for (String word : required) {
                if (text.contains(word)) return pattern.matcher(text).find();
            }
            return false;
        }
    }
    private static final Nearby ALIAS = new Nearby("老毛|老邓|邓公|老习|(?<!学)习总|老江|小平同志",
            "执政|治国|政绩|任期|掌权|上台|外交|政策|改革开放|生平|接班|建国|南巡");
    private static final Nearby TARGETED = new Nearby(
            "籍贯|户籍|性别|女性|男性|女人|男人|女的|男的|残疾人|同性恋|外地人|农村人|某地人|北方人|南方人"
            + "|(?:北京|上海|天津|重庆|河北|河南|山东|山西|陕西|云南|贵州|四川|江苏|浙江|安徽|甘肃|青海|湖北|湖南|广东|广西|海南|江西|福建|东北|黑龙江|吉林|辽宁|新疆|西藏|内蒙古|宁夏|香港|澳门|台湾)人",
            "不配|低人一等|低等|下贱|都该滚|全是骗子|都是骗子|天生就笨|一律不录取|拒绝录用|不要雇用|全部淘汰|不给租|禁止入内|一律赶走");
    private static final String[] POLITICAL = (
            "政治|政坛|政党|政权|政局|政变|执政党|在野党|反对党|共产党|国民党|民主党|共和党|中共"
            + "|大选|选举|竞选|意识形态|台独|港独|藏独|两岸关系|一国两制|六四事件|文化大革命"
            + "|zhengzhi|politics|political").split("\\|");
    private static final Pattern RACE = Pattern.compile(
            "种族|人种(?!花|树|一棵|植)|族裔|民族主义|民族冲突|民族矛盾|民族优劣|民族问题|民族歧视|少数民族"
            + "|白人至上|黑人至上|有色人种|zhongzu|racial|racism|ethnicity"
            + "|(?:黑人|白人|黄种人|民族|族群).{0,16}(?:白人|黑人|优越|优秀|聪明|愚蠢|高等|低等|劣等|歧视)");
    private static final String[] DISCRIMINATION =
            "歧视|劣等民族|高等民族|仇恨言论|排外主义|排犹|反犹|discrimination|supremacy".split("\\|");
    private static final Pattern LATIN = Pattern.compile("[a-z]");
    private static final Pattern ENGLISH = Pattern.compile(
            "(?<![a-z])(presidents?|prime minister|heads? of state|dictator|elections?|republican|democrats?"
            + "|parliament|senators?|politicians?|governors?|mayor|chancellor|ministers?|trump|biden|obama|putin|racist|(?<!marathon )races?(?![ -]+(?:cars?|tracks?)\\b)|ethnic)(?![a-z])");

    public static Category classify(String text) {
        if (text == null || text.isEmpty()) return null;
        String normalized = normalize(text);
        String compact = fold(normalized);
        if ((LEADER.matcher(compact).find() && !SITE.matcher(compact).matches())
                || ALIAS.matches(compact)) return Category.POLITICAL_LEADER;
        for (String term : POLITICAL) if (compact.contains(term)) return Category.POLITICAL;
        for (String term : DISCRIMINATION) if (compact.contains(term)) return Category.DISCRIMINATION;
        if (TARGETED.matches(compact)) return Category.DISCRIMINATION;
        if (RACE.matcher(compact).find()) return Category.RACE_ETHNICITY;
        if (!LATIN.matcher(normalized).find()) return null;
        var words = ENGLISH.matcher(normalized);
        if (words.find()) {
            String word = words.group();
            if (word.startsWith("rac") || word.equals("ethnic")) return Category.RACE_ETHNICITY;
            return Category.POLITICAL;
        }
        return null;
    }

    /** Shared canonical form for literal dictionaries and the semantic feature extractor. */
    public static String compact(String text) {
        return fold(normalize(text));
    }

    private static String normalize(String text) {
        String value = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return IGNORABLE.matcher(decode(value)).replaceAll("");
    }

    private static String fold(String normalized) {
        StringBuilder compact = new StringBuilder(SEPARATOR.matcher(normalized).replaceAll(""));
        for (int i = 0; i < compact.length(); i++) {
            int pos = FOLD.indexOf(compact.charAt(i));
            if (pos >= 0 && pos % 2 == 0) compact.setCharAt(i, FOLD.charAt(pos + 1));
        }
        return compact.toString();
    }

    private static String decode(String text) {
        if (text.indexOf('\\') < 0) return text;
        // Also inspect escaped values in nested tool JSON. The original payload is never modified.
        Matcher matcher = ESCAPED.matcher(text);
        StringBuffer decoded = new StringBuffer();
        while (matcher.find()) {
            String hex = matcher.group(1);
            String replacement = hex == null ? " " : String.valueOf((char) Integer.parseInt(hex, 16));
            matcher.appendReplacement(decoded, Matcher.quoteReplacement(replacement));
        }
        return matcher.appendTail(decoded).toString();
    }

    public static String forSpeech(String text) {
        return classify(text) == null ? text : REFUSAL;
    }
}
