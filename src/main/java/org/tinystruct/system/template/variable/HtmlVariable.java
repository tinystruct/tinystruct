/*******************************************************************************
 * Copyright  (c) 2013, 2026 James M. ZHOU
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
package org.tinystruct.system.template.variable;

/**
 * A string variable whose value is trusted markup and is therefore inserted into templates
 * without HTML escaping. Templates escape every other variable by default.
 * <p>
 * Only use this for content the application itself produced or sanitized. Never wrap request
 * parameters or other user-supplied text.
 */
public class HtmlVariable extends StringVariable {
    public HtmlVariable(String name, String value) {
        super(name, value);
    }
}
