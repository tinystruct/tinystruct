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
package org.tinystruct.system;

import org.tinystruct.ApplicationException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * ClassFileLoader loads class files dynamically from the specified path.
 * It extends ClassLoader to provide custom class loading functionality.
 */
public final class ClassFileLoader extends ClassLoader {

    private static final Logger logger = Logger.getLogger(ClassFileLoader.class.getName());
    private static final Pattern VALID_CLASS_NAME =
            Pattern.compile("^[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*$");

    private final Configuration<String> config;

    private ClassFileLoader() {
        config = new Settings("application.properties");
    }

    public static ClassFileLoader getInstance() {
        return SingletonHolder.loader;
    }

    @Override
    public Class<?> findClass(String name) {
        return loadFromAppsPath(config.get("default.apps.path"), name);
    }

    public Class<?> findClass(String path, String simpleClassName) {
        // Resolve against the supplied path directly without mutating the shared singleton Configuration.
        return loadFromAppsPath(path, simpleClassName);
    }

    private Class<?> loadFromAppsPath(String appsPath, String rawName) {
        try {
            String cleanClassName = sanitizeClassName(rawName);
            String appsPackage = config.get("default.apps.package");
            Path baseDir = resolveBaseDirectory(appsPath, config.get("system.directory"), appsPackage);
            Path classFile = resolveClassFile(baseDir, cleanClassName);

            byte[] data = getBytes(classFile);
            String binaryName = (appsPackage != null && !appsPackage.isEmpty())
                    ? appsPackage + "." + cleanClassName
                    : cleanClassName;
            return defineClass(binaryName, data, 0, data.length);
        } catch (ApplicationException | IllegalArgumentException e) {
            logger.severe(e.getMessage());
            return null;
        }
    }

    static String sanitizeClassName(String rawName) {
        if (rawName == null || rawName.trim().isEmpty()) {
            throw new IllegalArgumentException("Class name cannot be empty");
        }
        String candidate = rawName.trim();
        if (candidate.endsWith(".class")) {
            candidate = candidate.substring(0, candidate.length() - ".class".length());
        }
        if (!VALID_CLASS_NAME.matcher(candidate).matches()) {
            throw new IllegalArgumentException("Invalid class name: " + rawName);
        }
        return candidate;
    }

    static Path resolveBaseDirectory(String appsPath, String systemDir, String appsPackage) {
        String effectiveAppsPath = appsPath != null ? appsPath.trim() : "";
        Path root;
        Path appsPathObj = Path.of(effectiveAppsPath);
        if (effectiveAppsPath.startsWith("/") || appsPathObj.isAbsolute()) {
            root = appsPathObj;
        } else {
            String sysDir = (systemDir != null && !systemDir.trim().isEmpty()) ? systemDir.trim() : ".";
            root = Path.of(sysDir).resolve(effectiveAppsPath);
        }
        if (appsPackage != null && !appsPackage.trim().isEmpty()) {
            String trimmedPkg = appsPackage.trim();
            if (!VALID_CLASS_NAME.matcher(trimmedPkg).matches()) {
                throw new IllegalArgumentException("Invalid default.apps.package: " + appsPackage);
            }
            for (String segment : trimmedPkg.split("\\.")) {
                if (!segment.isEmpty()) {
                    root = root.resolve(segment);
                }
            }
        }
        return root.toAbsolutePath().normalize();
    }

    static Path resolveClassFile(Path baseDir, String cleanClassName) {
        Path normalizedBase = baseDir.toAbsolutePath().normalize();
        String relFile = cleanClassName.replace('.', '/') + ".class";
        Path resolved = normalizedBase.resolve(relFile).normalize();
        if (!resolved.startsWith(normalizedBase) || resolved.equals(normalizedBase)) {
            throw new IllegalArgumentException("Resolved class path escapes base directory: " + cleanClassName);
        }
        return resolved;
    }

    private byte[] getBytes(Path classFile) throws ApplicationException {
        try {
            return Files.readAllBytes(classFile);
        } catch (IOException e) {
            throw new ApplicationException(e.getMessage(), e);
        }
    }

    // SingletonHolder pattern to ensure only one instance is created
    private static class SingletonHolder {
        static final ClassFileLoader loader = new ClassFileLoader();
    }
}