package com.app.persistence.admission;

import com.app.common.model.form.FormFieldType;
import com.app.common.model.form.FormLayoutMode;
import org.bson.Document;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Deliberately bounded, public LANDING projection from a stored TEST snapshot.
 * No mutable graph, task, execution, raw metadata, hidden/default values, expressions
 * or credential-bearing structures are returned. Only explicitly visible authored
 * display text is eligible. Unsupported behavior is denied rather than silently changed.
 */
final class TestFormLandingProjection {
    private static final int MAX_FIELDS = 100;
    private static final int MAX_OPTIONS = 100;
    private static final int MAX_BYTES = 128 * 1024;
    private static final Set<String> PAGE_KEYS = Set.of("pageId", "title", "descriptionHtml",
            "submitButtonLabel", "layoutMode", "fields", "_class");
    private static final Set<String> FIELD_KEYS = Set.of("key", "type", "label", "description", "required",
            "placeholder", "defaultValue", "visibleWhen", "requiredWhen", "minLength", "maxLength",
            "min", "max", "pattern", "options", "pii", "layout", "metadata", "_class");
    private static final Set<String> LAYOUT_KEYS = Set.of("x", "y", "w", "h", "_class");
    private static final Set<String> RESERVED_KEYS = Set.of("__proto__", "constructor", "prototype", "toString",
            "toLocaleString", "valueOf", "hasOwnProperty", "isPrototypeOf", "propertyIsEnumerable",
            "__defineGetter__", "__defineSetter__", "__lookupGetter__", "__lookupSetter__");
    private static final Set<FormFieldType> FIELD_TYPES = Set.of(FormFieldType.TEXT, FormFieldType.TEXTAREA,
            FormFieldType.EMAIL, FormFieldType.NUMBER, FormFieldType.PHONE, FormFieldType.SELECT,
            FormFieldType.RADIO, FormFieldType.CHECKBOX, FormFieldType.DATE, FormFieldType.DATETIME,
            FormFieldType.CONSENT, FormFieldType.SECTION_HEADER);
    private static final Set<String> CONTAINER_TAGS = Set.of("p", "h1", "h2", "h3", "h4", "h5", "h6",
            "strong", "b", "em", "i", "u", "s", "del", "blockquote", "ul", "ol", "li", "pre", "code");
    private static final Set<String> VOID_TAGS = Set.of("br", "hr");
    private static final Pattern STATIC_TAG = Pattern.compile("<(/?)([a-z][a-z0-9]*)( ?/?)>");

    enum Phase { LANDING }
    record View(Phase phase, String workflowName, Page page) {
        @Override public String toString() { return "TestLandingView[redacted]"; }
    }
    record Page(String pageId, String title, String descriptionHtml, String submitButtonLabel,
                FormLayoutMode layoutMode, List<Field> fields) {
        Page { fields = List.copyOf(fields); }
        @Override public String toString() { return "TestLandingPage[redacted]"; }
    }
    record Field(String key, FormFieldType type, String label, String description, boolean required,
                 String placeholder, Integer minLength, Integer maxLength, Double min, Double max,
                 List<String> options, boolean pii, Grid layout) {
        Field { options = List.copyOf(options); }
        @Override public String toString() { return "TestLandingField[redacted]"; }
    }
    record Grid(int x, int y, int w, int h) {}

    static final class UnsupportedForm extends RuntimeException {
        UnsupportedForm() { super("External TEST form presentation unavailable"); }
    }

    private TestFormLandingProjection() {}

    static View project(Document stored) {
        if (stored == null || !(stored.get("trigger") instanceof Document trigger)
                || !"FORM".equals(trigger.get("type")) || !(trigger.get("form") instanceof Document form)
                || !Boolean.TRUE.equals(form.get("active"))) throw unsupported();
        // The external capability does not waive an explicitly restricted form auth
        // mode or CAPTCHA requirement. Their semantics need a dedicated future path.
        Object authMode = form.get("authMode");
        if (authMode != null && !"PUBLIC".equals(authMode)) throw unsupported();
        Object captcha = form.get("captchaEnabled");
        if (captcha != null && !Boolean.FALSE.equals(captcha)) throw unsupported();
        if (!(form.get("landingPage") instanceof Document schema)
                || !Set.of("pages", "_class").containsAll(schema.keySet())
                || !(schema.get("pages") instanceof List<?> pages) || pages.size() != 1
                || !(pages.getFirst() instanceof Document page) || !PAGE_KEYS.containsAll(page.keySet())
                || !(page.get("fields") instanceof List<?> fields) || fields.size() > MAX_FIELDS)
            throw unsupported();

        var budget = new Budget();
        String workflowName = budget.text(stored.get("name"), 256, false);
        String pageId = budget.text(page.get("pageId"), 128, false);
        String title = budget.text(page.get("title"), 512, false);
        String description = budget.text(page.get("descriptionHtml"), 8192, false);
        validateStaticHtml(description);
        String submit = budget.text(page.get("submitButtonLabel"), 128, false);
        FormLayoutMode mode = page.get("layoutMode") == null ? FormLayoutMode.STACK
                : enumValue(FormLayoutMode.class, page.get("layoutMode"));
        var projected = new ArrayList<Field>();
        var keys = new HashSet<String>();
        for (Object value : fields) {
            if (!(value instanceof Document field) || !FIELD_KEYS.containsAll(field.keySet())) throw unsupported();
            String key = budget.text(field.get("key"), 64, true);
            if (!key.matches("[A-Za-z0-9_][A-Za-z0-9_-]{0,63}") || RESERVED_KEYS.contains(key)
                    || !keys.add(key)) throw unsupported();
            FormFieldType type = enumValue(FormFieldType.class, field.get("type"));
            if (!FIELD_TYPES.contains(type)) throw unsupported();
            Object defaultValue = field.get("defaultValue");
            if (defaultValue != null && !"".equals(defaultValue)) throw unsupported();
            requireBlank(field.get("visibleWhen"));
            requireBlank(field.get("requiredWhen"));
            requireBlank(field.get("pattern"));
            Object metadata = field.get("metadata");
            if (metadata != null && (!(metadata instanceof Document map) || !map.isEmpty())) throw unsupported();

            String label = budget.text(field.get("label"), 512, true);
            String detail = budget.text(field.get("description"), 2048, false);
            String placeholder = budget.text(field.get("placeholder"), 512, false);
            boolean required = bool(field.get("required"));
            boolean pii = bool(field.get("pii"));
            Integer minLength = integer(field.get("minLength"), 0, 4096);
            Integer maxLength = integer(field.get("maxLength"), 0, 4096);
            Double min = numeric(field.get("min"));
            Double max = numeric(field.get("max"));
            if (minLength != null && maxLength != null && minLength > maxLength
                    || min != null && max != null && min > max) throw unsupported();
            if (type == FormFieldType.SECTION_HEADER && (required || pii || minLength != null
                    || maxLength != null || min != null || max != null)) throw unsupported();
            List<String> options = options(field.get("options"), type, budget);
            Grid layout = layout(field.get("layout"));
            if (mode == FormLayoutMode.GRID && layout == null) throw unsupported();
            projected.add(new Field(key, type, label, detail, required, placeholder,
                    minLength, maxLength, min, max, options, pii, layout));
        }
        return new View(Phase.LANDING, workflowName, new Page(pageId, title, description, submit, mode, projected));
    }

    private static List<String> options(Object value, FormFieldType type, Budget budget) {
        boolean needs = type == FormFieldType.SELECT || type == FormFieldType.RADIO;
        if (value == null) {
            if (needs) throw unsupported();
            return List.of();
        }
        if (!(value instanceof List<?> list) || list.size() > MAX_OPTIONS
                || (needs && list.isEmpty()) || (!needs && !list.isEmpty())) throw unsupported();
        var result = new ArrayList<String>();
        var seen = new HashSet<String>();
        for (Object raw : list) {
            String option = budget.text(raw, 256, true);
            if (!seen.add(option)) throw unsupported();
            result.add(option);
        }
        return result;
    }

    private static Grid layout(Object value) {
        if (value == null) return null;
        if (!(value instanceof Document doc) || !LAYOUT_KEYS.containsAll(doc.keySet())) throw unsupported();
        Integer x = integer(doc.get("x"), 0, 11), y = integer(doc.get("y"), 0, 1000);
        Integer w = integer(doc.get("w"), 1, 12), h = integer(doc.get("h"), 1, 100);
        if (x == null || y == null || w == null || h == null || x + w > 12) throw unsupported();
        return new Grid(x, y, w, h);
    }

    private static boolean bool(Object v) {
        if (v == null) return false;
        if (!(v instanceof Boolean flag)) throw unsupported();
        return flag;
    }

    private static Integer integer(Object v, int min, int max) {
        if (v == null) return null;
        if (!(v instanceof Integer n) || n < min || n > max) throw unsupported();
        return n;
    }

    private static Double numeric(Object v) {
        if (v == null) return null;
        if (!(v instanceof Double || v instanceof Integer || v instanceof Long)) throw unsupported();
        double n = ((Number) v).doubleValue();
        if (!Double.isFinite(n) || Math.abs(n) > 1e12) throw unsupported();
        return n;
    }

    private static <T extends Enum<T>> T enumValue(Class<T> type, Object value) {
        if (!(value instanceof String text)) throw unsupported();
        try { return Enum.valueOf(type, text); }
        catch (IllegalArgumentException ignored) { throw unsupported(); }
    }

    private static void requireBlank(Object value) {
        if (value != null && (!(value instanceof String text) || !text.isBlank())) throw unsupported();
    }

    /**
     * Static rich typography only. No attributes, hyperlinks, images, SVG,
     * executable tags, comments or malformed nesting. Text entities remain text
     * in the browser HTML parser; existing frontend sanitizer is still required.
     * This validation is bounded, single-pass and never parses external resources.
     */
    private static void validateStaticHtml(String html) {
        if (html == null) return;
        var open = new ArrayDeque<String>();
        int pos = 0;
        while ((pos = html.indexOf('<', pos)) >= 0) {
            int end = html.indexOf('>', pos + 1);
            if (end < 0 || end - pos > 16) throw unsupported();
            var matcher = STATIC_TAG.matcher(html.substring(pos, end + 1));
            if (!matcher.matches()) throw unsupported();
            String tag = matcher.group(2);
            boolean close = !matcher.group(1).isEmpty(), selfClose = matcher.group(3).contains("/");
            if (VOID_TAGS.contains(tag)) {
                if (close) throw unsupported();
            } else {
                if (!CONTAINER_TAGS.contains(tag) || selfClose) throw unsupported();
                if (close) {
                    if (open.isEmpty() || !tag.equals(open.pop())) throw unsupported();
                } else {
                    if (open.size() >= 32) throw unsupported();
                    open.push(tag);
                }
            }
            pos = end + 1;
        }
        if (!open.isEmpty()) throw unsupported();
    }

    private static final class Budget {
        private int bytes;
        String text(Object value, int max, boolean required) {
            if (value == null) {
                if (required) throw unsupported();
                return null;
            }
            if (!(value instanceof String text) || text.length() > max || (required && text.isBlank()))
                throw unsupported();
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t') throw unsupported();
                if (Character.isHighSurrogate(c)) {
                    if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) throw unsupported();
                } else if (Character.isLowSurrogate(c)) throw unsupported();
            }
            bytes += text.getBytes(StandardCharsets.UTF_8).length;
            if (bytes > MAX_BYTES) throw unsupported();
            return text;
        }
    }

    private static UnsupportedForm unsupported() { return new UnsupportedForm(); }
}
