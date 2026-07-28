package com.eternity.infinitytower.util;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class TextUtil {

    private static final Pattern HEX_1 = Pattern.compile("&#([A-Fa-f0-9]{6})");
    private static final Pattern HEX_2 = Pattern.compile("#([A-Fa-f0-9]{6})");

    // cor inicial da mensagem (codigo legacy "&c"), usada pra escolher qual
    // variante colorida do icone (raretags:*_indicator, resourcepack abtall)
    // combina com a mensagem - cada cor e um glifo DIFERENTE (textura ja vem
    // pre-colorida), nao da pra so "tintar" um unico glifo com o codigo de
    // cor de sempre.
    private static final Pattern LEADING_LEGACY_COLOR = Pattern.compile("^&([0-9A-Fa-f])");

    // ✅ raretags:*_indicator (ItemsAdder, resourcepack abtall) - definido em
    // ItemsAdder/contents/abtall/configs/myindicator.yml. Sempre usado com
    // "&f" na frente (o glifo ja vem colorido, "&f" e so o codigo neutro que
    // nao distorce a textura). Sem variante pra cinza/branco/preto - nesse
    // caso simplesmente nao entra icone.
    private static final Map<Character, String> INDICATOR_BY_COLOR = new HashMap<>();
    static {
        INDICATOR_BY_COLOR.put('a', "􏿘");
        INDICATOR_BY_COLOR.put('2', "􏿘");
        INDICATOR_BY_COLOR.put('c', "􏿖");
        INDICATOR_BY_COLOR.put('4', "􏿖");
        INDICATOR_BY_COLOR.put('e', "􏿔");
        INDICATOR_BY_COLOR.put('6', "􏿔");
        INDICATOR_BY_COLOR.put('b', "􏿙");
        INDICATOR_BY_COLOR.put('3', "􏿙");
        INDICATOR_BY_COLOR.put('9', "􏿚");
        INDICATOR_BY_COLOR.put('1', "􏿚");
        INDICATOR_BY_COLOR.put('d', "􏿗");
        INDICATOR_BY_COLOR.put('5', "􏿗");
    }

    private TextUtil() {}

    // ✅ adiciona o icone raretags:*_indicator (cor combinando com o inicio
    // da mensagem) na frente dela, sempre com "&f". Se a cor inicial nao tem
    // variante de icone (cinza/branco/preto/sem cor), devolve sem mudanca.
    // So pra mensagem de chat (nao usar em lore/nome de item/titulo).
    public static String withIcon(String raw) {
        if (raw == null || raw.isBlank()) return raw;

        Matcher m = LEADING_LEGACY_COLOR.matcher(raw);
        if (!m.find()) return raw;

        String glyph = INDICATOR_BY_COLOR.get(Character.toLowerCase(m.group(1).charAt(0)));
        if (glyph == null) return raw;

        return "&f" + glyph + " " + raw;
    }

    public static String color(String input) {
        if (input == null) return "";
        String out = translateHex(input);
        out = out.replace("&", "§");
        return out;
    }

    private static String translateHex(String text) {
        text = replaceHex(text, HEX_1);
        text = replaceHex(text, HEX_2);
        return text;
    }

    private static String replaceHex(String text, Pattern pattern) {
        Matcher matcher = pattern.matcher(text);
        StringBuffer buffer = new StringBuffer();

        while (matcher.find()) {
            String hex = matcher.group(1);
            String replacement = "§x"
                    + "§" + hex.charAt(0) + "§" + hex.charAt(1)
                    + "§" + hex.charAt(2) + "§" + hex.charAt(3)
                    + "§" + hex.charAt(4) + "§" + hex.charAt(5);
            matcher.appendReplacement(buffer, replacement);
        }
        matcher.appendTail(buffer);
        return buffer.toString();
    }

    public static String applyPlaceholders(String text, int floor, int delay) {
        if (text == null) return "";
        return text.replace("{floor}", String.valueOf(floor))
                   .replace("{delay}", String.valueOf(delay));
    }
}
