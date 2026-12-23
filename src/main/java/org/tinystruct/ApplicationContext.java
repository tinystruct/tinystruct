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
package org.tinystruct;

import org.tinystruct.application.Context;

import java.io.ObjectStreamException;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Implementation of {@link Context} for application.
 *
 * @author James Zhou
 * @since 0.1.0
 */
public final class ApplicationContext extends HashMap<String, Object> implements Context {

    private static final String ID = "Id";

    /**
     * Optional lazy supplier used to materialize the context ID only when requested,
     * avoiding cryptographic random ID generation on stateless requests that never read it.
     */
    private transient Supplier<String> idSupplier;

    /**
     * Creates a new context backed by a compact initial map capacity sized for standard
     * HTTP request attributes (host, request, response, request path).
     */
    public ApplicationContext() {
        super(8);
    }

    /**
     * Registers a lazy supplier for this context's identifier. The supplier is invoked at most once,
     * the first time the id is read in any way: {@link #getId()}, {@link #getAttribute(String)}, or a
     * map operation such as {@code get("Id")}, {@code containsKey}, {@code putIfAbsent},
     * {@code computeIfAbsent}, iteration, {@code toString()} or serialization.
     * It is dropped when an id is set explicitly via {@link #setId(String)} or {@code put("Id", ...)}.
     *
     * @param idSupplier supplier producing the context identifier on demand
     */
    public void setIdSupplier(Supplier<String> idSupplier) {
        this.idSupplier = idSupplier;
    }

    /**
     * Invokes the pending id supplier once, if there is one and no id is stored yet.
     */
    private void materializeId() {
        Supplier<String> supplier = this.idSupplier;
        if (supplier != null) {
            this.idSupplier = null;
            if (!super.containsKey(ID)) {
                String supplied = supplier.get();
                if (supplied != null) {
                    super.put(ID, supplied);
                }
            }
        }
    }

    /**
     * Returns the context identifier, lazily invoking and caching the configured
     * {@link #idSupplier} on first access if no explicit ID has been set.
     *
     * @return the context identifier, or {@code ""} if none is available
     */
    @Override
    public String getId() {
        Object id = this.get(ID);
        return id != null ? id.toString() : "";
    }

    /**
     * Explicitly assigns the context identifier and clears any pending lazy supplier.
     *
     * @param Id the context identifier
     */
    @Override
    public void setId(String Id) {
        this.setAttribute(ID, Id);
    }

    @Override
    public void setAttribute(String name, Object value) {
        this.put(name, value);
    }

    @Override
    public Object getAttribute(String name) {
        return this.get(name);
    }

    @Override
    public void removeAttribute(String name) {
        this.remove(name);
    }

    @Override
    public String[] getAttributeNames() {
        return this.keySet().toArray(new String[]{});
    }

    /*
     * Map operations below keep the lazy id consistent: reading the id (directly or through a
     * view) materializes it, and writing or removing it drops the pending supplier.
     */

    @Override
    public Object get(Object key) {
        if (this.idSupplier != null && ID.equals(key)) materializeId();
        return super.get(key);
    }

    @Override
    public Object getOrDefault(Object key, Object defaultValue) {
        if (this.idSupplier != null && ID.equals(key)) materializeId();
        return super.getOrDefault(key, defaultValue);
    }

    @Override
    public boolean containsKey(Object key) {
        if (this.idSupplier != null && ID.equals(key)) materializeId();
        return super.containsKey(key);
    }

    @Override
    public Object put(String key, Object value) {
        if (ID.equals(key)) this.idSupplier = null;
        return super.put(key, value);
    }

    @Override
    public void putAll(Map<? extends String, ?> m) {
        if (m.containsKey(ID)) this.idSupplier = null;
        super.putAll(m);
    }

    @Override
    public Object remove(Object key) {
        if (ID.equals(key)) this.idSupplier = null;
        return super.remove(key);
    }

    @Override
    public void clear() {
        this.idSupplier = null;
        super.clear();
    }

    @Override
    public int size() {
        materializeId();
        return super.size();
    }

    @Override
    public boolean isEmpty() {
        materializeId();
        return super.isEmpty();
    }

    @Override
    public boolean containsValue(Object value) {
        materializeId();
        return super.containsValue(value);
    }

    @Override
    public Set<String> keySet() {
        materializeId();
        return super.keySet();
    }

    @Override
    public Collection<Object> values() {
        materializeId();
        return super.values();
    }

    @Override
    public Set<Map.Entry<String, Object>> entrySet() {
        materializeId();
        return super.entrySet();
    }

    @Override
    public void forEach(BiConsumer<? super String, ? super Object> action) {
        materializeId();
        super.forEach(action);
    }

    /*
     * HashMap implements these without calling get/put/remove, so they would otherwise see the id
     * as absent while the supplier is pending.
     */
    @Override
    public Object putIfAbsent(String key, Object value) {
        if (this.idSupplier != null && ID.equals(key)) materializeId();
        return super.putIfAbsent(key, value);
    }

    @Override
    public boolean remove(Object key, Object value) {
        if (this.idSupplier != null && ID.equals(key)) materializeId();
        return super.remove(key, value);
    }

    @Override
    public Object replace(String key, Object value) {
        if (this.idSupplier != null && ID.equals(key)) materializeId();
        return super.replace(key, value);
    }

    @Override
    public boolean replace(String key, Object oldValue, Object newValue) {
        if (this.idSupplier != null && ID.equals(key)) materializeId();
        return super.replace(key, oldValue, newValue);
    }

    @Override
    public Object computeIfAbsent(String key, Function<? super String, ?> mappingFunction) {
        if (this.idSupplier != null && ID.equals(key)) materializeId();
        return super.computeIfAbsent(key, mappingFunction);
    }

    @Override
    public Object computeIfPresent(String key, BiFunction<? super String, ? super Object, ?> remappingFunction) {
        if (this.idSupplier != null && ID.equals(key)) materializeId();
        return super.computeIfPresent(key, remappingFunction);
    }

    @Override
    public Object compute(String key, BiFunction<? super String, ? super Object, ?> remappingFunction) {
        if (this.idSupplier != null && ID.equals(key)) materializeId();
        return super.compute(key, remappingFunction);
    }

    @Override
    public Object merge(String key, Object value, BiFunction<? super Object, ? super Object, ?> remappingFunction) {
        if (this.idSupplier != null && ID.equals(key)) materializeId();
        return super.merge(key, value, remappingFunction);
    }

    @Override
    public void replaceAll(BiFunction<? super String, ? super Object, ?> function) {
        materializeId();
        super.replaceAll(function);
    }

    @Override
    public Object clone() {
        // A copy must not run the supplier a second time and end up with a different id.
        materializeId();
        return super.clone();
    }

    /**
     * The supplier is transient, so the id is stored before serialization writes the entries
     * (HashMap writes them before any subclass writeObject would run); a deserialized context then
     * has the same id instead of none.
     */
    private Object writeReplace() throws ObjectStreamException {
        materializeId();
        return this;
    }
}
