/*******************************************************************************
 * Copyright  (c) 2013, 2025 James M. ZHOU
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *******************************************************************************/
package org.tinystruct.dom;

import org.tinystruct.ApplicationException;
import org.tinystruct.system.Resources;
import org.xml.sax.EntityResolver;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.io.StringReader;
import java.util.HashMap;
import java.util.Map;

public class XHTMLEntityResolver implements EntityResolver {

    private static final Map<String, String> mapping = new HashMap<String, String>();

    static {
        mapping.put(XHTML.Transitional.PUBLIC,
                "org/mover/services/application/xhtml1-transitional.dtd");
        mapping.put(XHTML.Strict.PUBLIC,
                "org/mover/services/application/xhtml1-strict.dtd");
        mapping.put(XHTML.Frameset.PUBLIC,
                "org/mover/services/application/xhtml1-frameset.dtd");
        mapping.put(XHTML.Latin.PUBLIC,
                "org/mover/services/application/xhtml-lat1.ent");
        mapping.put(XHTML.Symbols.PUBLIC,
                "org/mover/services/application/xhtml-symbol.ent");
        mapping.put(XHTML.Special.PUBLIC,
                "org/mover/services/application/xhtml-special.ent");
    }

    /**
     * Converts a known XHTML public DTD into a local classpath InputSource; returns an
     * empty InputSource (never {@code null}) for unrecognized entities to prevent XXE/SSRF.
     */
    @Override
    public InputSource resolveEntity(String publicId, String systemId)
            throws SAXException {

        if (publicId != null && mapping.containsKey(publicId)) {
            try {
                InputSource resolved = this.getInputSource(mapping.get(publicId));
                if (resolved != null) {
                    return resolved;
                }
            } catch (ApplicationException ignored) {
                // Fall back to empty InputSource below
            }
        }

        return new InputSource(new StringReader(""));
    }

    private InputSource getInputSource(String path) throws ApplicationException {
        if (path != null && !path.startsWith("http://") && !path.startsWith("https://")) {
            try {
                return new InputSource(Resources.getResourceAsStream(path));
            } catch (IOException e) {
                throw new ApplicationException(e.getMessage(), e);
            }
        }
        return null;
    }
}
