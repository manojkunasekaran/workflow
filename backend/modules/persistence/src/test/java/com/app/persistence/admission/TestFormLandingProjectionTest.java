package com.app.persistence.admission;

import com.app.common.model.form.FormFieldType;
import com.app.common.model.form.FormLayoutMode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TestFormLandingProjectionTest {
    @Test
    void projectsOnlyVisibleTypedLandingFieldsAndStaticRichText() throws Exception {
        Document field = field("email", "EMAIL", "Email address").append("required", true)
                .append("pii", true).append("placeholder", "you@example.test").append("maxLength", 128);
        Document select = field("choice", "SELECT", "Choose one")
                .append("options", List.of("One", "Two")).append("layout", layout());
        Document stored = form(List.of(field, select));
        stored.append("tasks", List.of(new Document("credentials", "never-disclose")))
                .append("variables", new Document("secret", "never-disclose"));
        Document config = config(stored);
        config.append("redirectUrl", "https://private.example.test").append("completionMessage", "not landing");
        var view = TestFormLandingProjection.project(stored);
        assertEquals(TestFormLandingProjection.Phase.LANDING, view.phase());
        assertEquals("Draft form", view.workflowName());
        assertEquals("page-1", view.page().pageId());
        assertEquals("<p>Hello <strong>tester</strong></p>", view.page().descriptionHtml());
        assertEquals(FormLayoutMode.STACK, view.page().layoutMode());
        assertEquals(FormFieldType.EMAIL, view.page().fields().getFirst().type());
        assertTrue(view.page().fields().getFirst().pii());
        assertEquals(128, view.page().fields().getFirst().maxLength());
        assertEquals(List.of("One", "Two"), view.page().fields().get(1).options());
        assertThrows(UnsupportedOperationException.class, () -> view.page().fields().clear());
        assertThrows(UnsupportedOperationException.class, () -> view.page().fields().get(1).options().clear());
        assertFalse(view.toString().contains("Draft form"));
        assertFalse(view.page().fields().getFirst().toString().contains("Email address"));
        String json = new ObjectMapper().writeValueAsString(view);
        assertTrue(json.contains("Email address"));
        assertFalse(json.contains("never-disclose"));
        assertFalse(json.contains("private.example.test"));
        assertFalse(json.contains("credentials"));
        assertFalse(json.contains("variables"));
        assertFalse(json.contains("defaultValue"));
        assertFalse(json.contains("metadata"));
        assertFalse(json.contains("pattern"));
    }

    @Test
    void hiddenPrefilledConditionalRegexAndArbitraryMetadataNeverProject() {
        for (Document unsafe : List.of(
                field("hidden", "HIDDEN", "hidden").append("defaultValue", "secret"),
                field("text", "TEXT", "label").append("defaultValue", "private-value"),
                field("text", "TEXT", "label").append("defaultValue", " "),
                field("text", "TEXT", "label").append("visibleWhen", "private == 'secret'"),
                field("text", "TEXT", "label").append("requiredWhen", "private"),
                field("text", "TEXT", "label").append("pattern", "private"),
                field("text", "TEXT", "label").append("metadata", new Document("credential", "secret")),
                field("text", "TEXT", "label").append("unknownProperty", "secret"),
                field("file", "FILE", "file"), field("multi", "MULTI_SELECT", "multi"))) {
            var failure = assertThrows(TestFormLandingProjection.UnsupportedForm.class,
                    () -> TestFormLandingProjection.project(form(List.of(unsafe))));
            assertEquals("External TEST form presentation unavailable", failure.getMessage());
        }
    }

    @Test
    void restrictedAuthModeCaptchaAndMultiplePagesAreDenied() {
        for (Object mode : List.of("ORG_MEMBER", "INVITE_TOKEN", "UNKNOWN")) {
            Document source = form(List.of(field("name", "TEXT", "Name")));
            config(source).append("authMode", mode);
            assertThrows(TestFormLandingProjection.UnsupportedForm.class, () -> TestFormLandingProjection.project(source));
        }
        var captcha = form(List.of(field("name", "TEXT", "Name")));
        config(captcha).append("captchaEnabled", true);
        assertThrows(TestFormLandingProjection.UnsupportedForm.class, () -> TestFormLandingProjection.project(captcha));
        var multi = form(List.of(field("name", "TEXT", "Name")));
        config(multi).get("landingPage", Document.class).put("pages", List.of(page(multi), page(multi)));
        assertThrows(TestFormLandingProjection.UnsupportedForm.class, () -> TestFormLandingProjection.project(multi));
    }

    @Test
    void rejectsExecutableOrUnexpectedHtmlAndAllowsOnlyBoundedStaticTypography() {
        for (String unsafe : List.of("<script>alert(1)</script>", "<p onclick='x'>Text</p>",
                "<a href='https://example.test'>link</a>", "<svg><style>x</style></svg>",
                "<p><em>unclosed</p>", "<!-- comment -->", "<p><img src=x></p>",
                "<p/><p>text</p>", "<math>x</math>")) {
            var source = form(List.of(field("name", "TEXT", "Name")));
            page(source).put("descriptionHtml", unsafe);
            assertThrows(TestFormLandingProjection.UnsupportedForm.class, () -> TestFormLandingProjection.project(source));
        }
        var safe = form(List.of(field("name", "TEXT", "Name")));
        page(safe).put("descriptionHtml", "<p>Hello&nbsp;<em>world</em><br /><strong>&lt;safe&gt;</strong></p>");
        assertEquals("<p>Hello&nbsp;<em>world</em><br /><strong>&lt;safe&gt;</strong></p>",
                TestFormLandingProjection.project(safe).page().descriptionHtml());
    }

    @Test
    void rejectsPrototypeKeysDuplicatesInvalidChoicesAndLayout() {
        for (String key : List.of("__proto__", "constructor", "prototype", "toString", "a.b", "$eval")) {
            assertThrows(TestFormLandingProjection.UnsupportedForm.class,
                    () -> TestFormLandingProjection.project(form(List.of(field(key, "TEXT", "Name")))));
        }
        assertThrows(TestFormLandingProjection.UnsupportedForm.class,
                () -> TestFormLandingProjection.project(form(List.of(field("dup", "TEXT", "A"), field("dup", "TEXT", "B")))));
        assertThrows(TestFormLandingProjection.UnsupportedForm.class,
                () -> TestFormLandingProjection.project(form(List.of(field("select", "SELECT", "A").append("options", List.of("x", "x"))))));
        var grid = form(List.of(field("name", "TEXT", "Name").append("layout", new Document("x", 11)
                .append("y", 0).append("w", 12).append("h", 1))));
        page(grid).put("layoutMode", "GRID");
        assertThrows(TestFormLandingProjection.UnsupportedForm.class, () -> TestFormLandingProjection.project(grid));
        var valid = form(List.of(field("name", "TEXT", "Name").append("layout", layout())));
        page(valid).put("layoutMode", "GRID");
        assertEquals(12, TestFormLandingProjection.project(valid).page().fields().getFirst().layout().w());
    }

    @Test
    void enforcesTextCountAggregateBudgetAndNumericBounds() {
        var fields = new ArrayList<Document>();
        for (int i = 0; i < 101; i++) fields.add(field("f" + i, "TEXT", "Name"));
        assertThrows(TestFormLandingProjection.UnsupportedForm.class, () -> TestFormLandingProjection.project(form(fields)));
        fields.removeLast();
        for (var field : fields) field.append("description", "x".repeat(2048));
        assertThrows(TestFormLandingProjection.UnsupportedForm.class, () -> TestFormLandingProjection.project(form(fields)));
        assertThrows(TestFormLandingProjection.UnsupportedForm.class,
                () -> TestFormLandingProjection.project(form(List.of(field("n", "NUMBER", "N").append("min", Double.NaN)))));
        assertThrows(TestFormLandingProjection.UnsupportedForm.class,
                () -> TestFormLandingProjection.project(form(List.of(field("n", "NUMBER", "N").append("min", 3.0).append("max", 1.0)))));
        assertThrows(TestFormLandingProjection.UnsupportedForm.class,
                () -> TestFormLandingProjection.project(form(List.of(field("txt", "TEXT", "x".repeat(513))))));
    }

    static Document form(List<Document> fields) {
        Document page = new Document("pageId", "page-1").append("title", "Test landing")
                .append("descriptionHtml", "<p>Hello <strong>tester</strong></p>")
                .append("submitButtonLabel", "Next").append("layoutMode", "STACK").append("fields", fields);
        return new Document("name", "Draft form").append("trigger", new Document("type", "FORM").append("form",
                new Document("active", true).append("slug", "example").append("authMode", "PUBLIC")
                        .append("captchaEnabled", false).append("landingPage", new Document("pages", List.of(page)))));
    }
    private static Document config(Document stored) { return stored.get("trigger", Document.class).get("form", Document.class); }
    private static Document page(Document stored) {
        return config(stored).get("landingPage", Document.class).getList("pages", Document.class).getFirst();
    }
    static Document field(String key, String type, String label) {
        return new Document("key", key).append("type", type).append("label", label);
    }
    private static Document layout() { return new Document("x", 0).append("y", 0).append("w", 12).append("h", 1); }
}
