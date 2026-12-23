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

import org.tinystruct.system.Resources;
import org.xml.sax.EntityResolver;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.util.HashMap;
import java.util.Map;

public class DocumentEntityResolver implements EntityResolver {
    private static final String DOCTYPE_CONFIGURATION = "org/mover/services/application/application-1.0.dtd";

    private static final Map<String, String> doctypeMap = new HashMap<String, String>();

    static {
        doctypeMap.put("-//god.mover.com.cn//DTD APPLICATION Configuration 2.0//EN", DOCTYPE_CONFIGURATION);
    }

    /**
     * Converts a known public DTD into a local classpath InputSource; returns an empty
     * InputSource (never {@code null}) for unknown entities so XML parsers do not fetch
     * external network/filesystem URIs (mitigating XXE / SSRF, CWE-611).
     */
    @Override
    public InputSource resolveEntity(String publicId, String systemId)
            throws SAXException {
        InputSource source = null;

        try {
            if (publicId != null) {
                String path = doctypeMap.get(publicId);
                source = getInputSource(path, null);
            }
            if (source == null && systemId != null) {
                String path = doctypeMap.get(systemId);
                source = getInputSource(path, null);
            }
        } catch (Exception e) {
            throw new SAXException(e.toString());
        }

        return source != null ? source : new InputSource(new StringReader(""));
    }

    private InputSource getInputSource(String path, InputSource source) {
        if (path != null) {
            InputStream in;
            try {
                in = Resources.getResourceAsStream(path);
                source = new InputSource(in);
            } catch (IOException e) {
                // ignore, null is ok
            }
        }
        return source;
    }
}
