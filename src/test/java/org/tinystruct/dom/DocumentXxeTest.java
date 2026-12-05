package org.tinystruct.dom;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tinystruct.ApplicationException;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every Document entry point must refuse to resolve external entities (OWASP XXE).
 */
class DocumentXxeTest {

    private static final String SECRET = "TOP-SECRET-42";

    private static String xxe(Path secret) {
        return "<?xml version=\"1.0\"?>"
                + "<!DOCTYPE r [<!ENTITY x SYSTEM \"" + secret.toUri() + "\">]>"
                + "<r>before&x;after</r>";
    }

    /** The entity must not expand: either the parse fails or the content lacks the secret. */
    private static void assertNoDisclosure(Document document) {
        Element root = document.getRoot();
        if (root != null) {
            assertFalse(root.toString().contains(SECRET), root.toString());
        }
    }

    @Test
    void readDoesNotResolveExternalEntities(@TempDir Path dir) throws Exception {
        Path secret = Files.writeString(dir.resolve("secret.txt"), SECRET);
        Document document = new Document();
        try {
            document.read(xxe(secret));
        } catch (ApplicationException expected) {
            // Rejecting the document is also safe.
        }
        assertNoDisclosure(document);
    }

    @Test
    void loadStreamDoesNotResolveExternalEntities(@TempDir Path dir) throws Exception {
        Path secret = Files.writeString(dir.resolve("secret.txt"), SECRET);
        Document document = new Document();
        document.load(new ByteArrayInputStream(xxe(secret).getBytes(StandardCharsets.UTF_8)));
        assertNoDisclosure(document);
    }

    @Test
    void loadUrlDoesNotResolveExternalEntities(@TempDir Path dir) throws Exception {
        Path secret = Files.writeString(dir.resolve("secret.txt"), SECRET);
        Path xml = Files.writeString(dir.resolve("doc.xml"), xxe(secret));
        Document document = new Document();
        document.load(xml.toUri().toURL());
        assertNoDisclosure(document);
    }

    @Test
    void entityExpansionBombIsRejected() {
        StringBuilder bomb = new StringBuilder("<?xml version=\"1.0\"?><!DOCTYPE r [<!ENTITY a0 \"lol\">");
        for (int i = 1; i <= 10; i++) {
            bomb.append("<!ENTITY a").append(i).append(" \"");
            for (int j = 0; j < 10; j++) {
                bomb.append("&a").append(i - 1).append(';');
            }
            bomb.append("\">");
        }
        bomb.append("]><r>&a10;</r>");

        assertThrows(ApplicationException.class, () -> new Document().read(bomb.toString()));
    }

    @Test
    void ordinaryDocumentsStillParse() throws Exception {
        Document document = new Document();
        assertTrue(document.read("<?xml version=\"1.0\"?><mapping><class name=\"A\" table=\"a\"/></mapping>"));
        assertEquals("mapping", document.getRoot().getName());
    }
}