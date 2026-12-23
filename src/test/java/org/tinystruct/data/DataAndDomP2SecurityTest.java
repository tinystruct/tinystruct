package org.tinystruct.data;

import org.junit.jupiter.api.Test;
import org.tinystruct.data.component.Builder;
import org.tinystruct.data.component.Builders;
import org.tinystruct.data.component.Field;
import org.tinystruct.data.component.FieldInfo;
import org.tinystruct.data.repository.H2Server;
import org.tinystruct.data.repository.MySQLServer;
import org.tinystruct.data.repository.PostgreSQLServer;
import org.tinystruct.data.repository.SQLServer;
import org.tinystruct.data.repository.SQLiteServer;
import org.tinystruct.data.tools.Generator;
import org.tinystruct.data.tools.H2Generator;
import org.tinystruct.data.tools.MSSQLGenerator;
import org.tinystruct.data.tools.MySQLGenerator;
import org.tinystruct.data.tools.PostgreSQLGenerator;
import org.tinystruct.data.tools.SQLiteGenerator;
import org.tinystruct.dom.DocumentEntityResolver;
import org.tinystruct.dom.XHTMLEntityResolver;
import org.tinystruct.system.ClassFileLoader;
import org.tinystruct.system.Settings;
import org.xml.sax.InputSource;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class DataAndDomP2SecurityTest {

    @Test
    void buildersBareSequenceAndDeepNestingParseInLinearTime() throws Exception {
        // 15,000 bare objects: previously copied the tail substring 15,000 times (~O(N^2))
        int count = 15_000;
        StringBuilder bareSeq = new StringBuilder(count * 12);
        for (int i = 0; i < count; i++) {
            if (i > 0) bareSeq.append(',');
            bareSeq.append("{\"i\":").append(i).append('}');
        }
        String payload = bareSeq.toString();

        Builders parsed = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            Builders b = new Builders();
            b.parse(payload);
            return b;
        });
        assertEquals(count, parsed.size());
        assertEquals(0, parsed.get(0).get("i"));
        assertEquals(count - 1, parsed.get(count - 1).get("i"));

        // 400-level nested JSON object: single-pass offset parser avoids 400x substring copies
        int depth = 400;
        StringBuilder nestedJson = new StringBuilder(depth * 8 + 16);
        for (int i = 0; i < depth; i++) {
            nestedJson.append("{\"a\":");
        }
        nestedJson.append("1");
        for (int i = 0; i < depth; i++) {
            nestedJson.append('}');
        }

        Builder root = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            Builder b = new Builder();
            b.parse(nestedJson.toString());
            return b;
        });
        assertNotNull(root.get("a"));
    }

    @Test
    void repositoriesRejectUnsafeTableAndColumnIdentifiersBeforeJdbc() {
        Field safeField = new Field();
        FieldInfo fi = new FieldInfo();
        fi.append("name", "title");
        fi.append("column", "title");
        fi.append("value", "hello");
        fi.append("type", "VARCHAR");
        safeField.append("title", fi);

        Field unsafeColField = new Field();
        FieldInfo badCol = new FieldInfo();
        badCol.append("name", "title");
        badCol.append("column", "title`) VALUES ('x'); DROP TABLE users; --");
        badCol.append("value", "hello");
        badCol.append("type", "VARCHAR");
        unsafeColField.append("title", badCol);

        Repository[] repos = {
                new MySQLServer(),
                new PostgreSQLServer(),
                new SQLiteServer(),
                new SQLServer(),
                new H2Server()
        };

        for (Repository repo : repos) {
            assertThrows(IllegalArgumentException.class,
                    () -> repo.append(safeField, "users; DROP TABLE users --"),
                    repo.getClass().getSimpleName() + ".append must reject unsafe table");
            assertThrows(IllegalArgumentException.class,
                    () -> repo.appendAndGetId(safeField, "users; DROP TABLE users --"),
                    repo.getClass().getSimpleName() + ".appendAndGetId must reject unsafe table");
            assertThrows(IllegalArgumentException.class,
                    () -> repo.update(safeField, "users WHERE 1=1 --"),
                    repo.getClass().getSimpleName() + ".update must reject unsafe table");
            assertThrows(IllegalArgumentException.class,
                    () -> repo.delete(1L, "users WHERE 1=1 --"),
                    repo.getClass().getSimpleName() + ".delete must reject unsafe table");
            assertThrows(IllegalArgumentException.class,
                    () -> repo.append(unsafeColField, "users"),
                    repo.getClass().getSimpleName() + ".append must reject unsafe column name");
        }
    }

    @Test
    void pojoGeneratorsRejectPathTraversalClassNamesAndSqlInjectedTableNames() {
        Generator[] generators = {
                new PostgreSQLGenerator(),
                new MSSQLGenerator(),
                new MySQLGenerator(),
                new SQLiteGenerator(),
                new H2Generator()
        };

        for (Generator gen : generators) {
            assertThrows(IllegalArgumentException.class,
                    () -> gen.create("../../EvilClass", "users"),
                    gen.getClass().getSimpleName() + " must reject path-traversal className");
            assertThrows(IllegalArgumentException.class,
                    () -> gen.create(" sub/Evil", "users"),
                    gen.getClass().getSimpleName() + " must reject slash in className");
            assertThrows(IllegalArgumentException.class,
                    () -> gen.create("User", "users' UNION SELECT 1,2,3 --"),
                    gen.getClass().getSimpleName() + " must reject SQL-injected table name");
        }
    }

    @Test
    void classFileLoaderBlocksTraversalAndDoesNotMutateSharedSettings() {
        Settings cfg = new Settings("application.properties");
        String originalAppsPath = cfg.get("default.apps.path");

        ClassFileLoader loader = ClassFileLoader.getInstance();
        assertNull(loader.findClass("../../Evil"));
        assertNull(loader.findClass("..\\..\\Evil"));
        assertNull(loader.findClass("/tmp/custom-apps", "../../Evil"));

        assertEquals(originalAppsPath, cfg.get("default.apps.path"),
                "ClassFileLoader.findClass(path, name) must not mutate shared application.properties settings");
    }

    @Test
    void legacyEntityResolversReturnEmptyInputSourceInsteadOfNullOnUnknownEntities() throws Exception {
        DocumentEntityResolver docResolver = new DocumentEntityResolver();
        InputSource unknownDoc = docResolver.resolveEntity("-//Unknown//DTD 1.0//EN", "http://169.254.169.254/latest/meta-data/");
        assertNotNull(unknownDoc, "DocumentEntityResolver must never return null (which triggers external XXE fetch)");
        assertNotNull(unknownDoc.getCharacterStream());

        XHTMLEntityResolver xhtmlResolver = new XHTMLEntityResolver();
        InputSource unknownXhtml = xhtmlResolver.resolveEntity("-//Unknown//DTD XHTML//EN", "file:///etc/passwd");
        assertNotNull(unknownXhtml, "XHTMLEntityResolver must never return null (which triggers external XXE fetch)");
        assertNotNull(unknownXhtml.getCharacterStream());
    }
}
