package org.tinystruct.system.template;

import org.junit.jupiter.api.Test;
import org.tinystruct.AbstractApplication;
import org.tinystruct.system.Settings;
import org.tinystruct.system.template.variable.HtmlVariable;
import org.tinystruct.system.template.variable.StringVariable;
import org.tinystruct.system.template.variable.Variable;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class TemplateEscapingTest {

    public static class App extends AbstractApplication {
        public App() {
            setConfiguration(new Settings());
        }

        @Override
        public void init() {
        }

        @Override
        public String version() {
            return "1.0";
        }
    }

    private static Map<String, Variable<?>> vars(Variable<?>... variables) {
        Map<String, Variable<?>> map = new HashMap<>();
        for (Variable<?> v : variables) {
            map.put(v.getName(), v);
        }
        return map;
    }

    private static final String PAYLOAD = "<script>alert(\"x\")</script>&'";
    private static final String ESCAPED = "&lt;script&gt;alert(&#34;x&#34;)&lt;/script&gt;&amp;&#39;";

    @Test
    void plainTextEscapesByDefaultAndKeepsHtmlVariableRaw() throws Exception {
        App app = new App();
        PlainText template = new PlainText(app, "a={%a%} b={%b%}",
                vars(new StringVariable("{%a%}", PAYLOAD), new HtmlVariable("{%b%}", "<b>ok</b>")));

        assertEquals("a=" + ESCAPED + " b=<b>ok</b>", template.parse());
    }

    @Test
    void defaultTemplateEscapesByDefaultAndKeepsHtmlVariableRaw() throws Exception {
        App app = new App();
        DefaultTemplate template = new DefaultTemplate(app,
                new ByteArrayInputStream("<p>{%a%}</p><div>{%b%}</div>".getBytes(StandardCharsets.UTF_8)),
                vars(new StringVariable("{%a%}", PAYLOAD), new HtmlVariable("{%b%}", "<b>ok</b>")));

        String out = template.parse();
        assertFalse(out.contains("<script>"), out);
        assertEquals(true, out.contains(ESCAPED), out);
        assertEquals(true, out.contains("<b>ok</b>"), out);
    }
}
