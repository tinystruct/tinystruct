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
package org.tinystruct.mail;

import org.tinystruct.ApplicationException;
import org.tinystruct.system.Configuration;

import jakarta.mail.*;
import java.util.Properties;


public class POP3Connection implements Connection {

    /**
     * Email Connection for POP3 protocol.
     * This connection is used for receiving emails only, not for sending.
     */
    private final Configuration<String> config;

    private Session session;
    private Store store;

    private String username;
    private String password;

    private String id;

    /**
     * Creates a new POP3 connection with the given configuration.
     *
     * @param properties Configuration properties for the connection
     * @throws ApplicationException if connection initialization fails
     */
    public POP3Connection(Configuration<String> properties) throws ApplicationException {
        this.config = properties;

        this.init();
    }

    private void init() throws ApplicationException {
        this.id = java.util.UUID.randomUUID().toString().replace("-", "");

        this.username = this.config.get("mail.smtp.username");
        this.password = this.config.get("mail.smtp.password");
        Properties props = buildSessionProperties(this.config);
        String autho = props.getProperty("mail.pop3.auth", "false");

        if ("true".equalsIgnoreCase(autho)) {
            jakarta.mail.Authenticator auth = new jakarta.mail.Authenticator() {
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    return new PasswordAuthentication(username, password);
                }
            };

            this.session = Session.getInstance(props, auth);
        } else {
            this.session = Session.getInstance(props);
        }

        try {
            this.store = this.session.getStore();
            this.store.connect();
        } catch (MessagingException e) {
            throw new ApplicationException(e.getMessage(), e);
        }
    }

    static Properties buildSessionProperties(Configuration<String> cfg) {
        // Use a dedicated Properties instance; never mutate JVM-wide System.getProperties().
        Properties props = new Properties();
        boolean isSSL = Boolean.parseBoolean(cfg.get("mail.smtp.starttls.enable"))
                || Boolean.parseBoolean(cfg.get("mail.pop3.ssl.enable"));
        String socketFactoryPort = cfg.get("mail.pop3.socketFactory.port");
        String protocol = cfg.get("mail.store.protocol");
        if (protocol != null && !protocol.trim().isEmpty()) {
            props.setProperty("mail.store.protocol", protocol.trim());
        }

        // Enforce server certificate hostname verification to prevent TLS MITM.
        props.setProperty("mail.pop3.ssl.checkserveridentity", "true");
        props.setProperty("mail.pop3s.ssl.checkserveridentity", "true");

        if (isSSL) {
            props.setProperty("mail.pop3.ssl.enable", "true");
            if (socketFactoryPort != null && !socketFactoryPort.trim().isEmpty()) {
                props.setProperty("mail.pop3.socketFactory.class", "javax.net.ssl.SSLSocketFactory");
                props.setProperty("mail.pop3.socketFactory.fallback", "false");
                props.setProperty("mail.pop3.socketFactory.port", socketFactoryPort.trim());
            }
        }

        String host = cfg.get("mail.pop3.host") != null ? cfg.get("mail.pop3.host").trim() : "";
        String port = cfg.get("mail.pop3.port") != null ? cfg.get("mail.pop3.port").trim() : "";
        String autho = cfg.get("mail.pop3.auth") != null ? cfg.get("mail.pop3.auth").trim() : "";

        props.setProperty("mail.pop3.host", host.isEmpty() ? "localhost" : host);
        props.setProperty("mail.pop3.port", port.isEmpty() ? "995" : port);
        props.setProperty("mail.pop3.auth", autho.isEmpty() ? "false" : autho);
        return props;
    }

    public Store getStore() throws ApplicationException {
        if (!this.store.isConnected()) {
            try {
                this.store.connect();
            } catch (MessagingException e) {

                throw new ApplicationException(e.getMessage(), e);
            }
        }

        return this.store;
    }

    @Override
	public Session getSession() {
        return this.session;
    }

    @Override
	public boolean available() {
        return this.store.isConnected();
    }

    @Override
	public void close() throws MessagingException {
        if (this.available())
            this.store.close();

        if (this.store.isConnected())
            this.store.close();
    }

    /**
     * Gets a folder from the POP3 store.
     *
     * @param folder The name of the folder to get
     * @return The requested folder
     * @throws MessagingException if folder access fails
     */
    public Folder getFolder(String folder)
            throws MessagingException {
        return this.store.getFolder(folder);
    }

    @Override
	public String getId() {
        return id;
    }

    @Override
	public PROTOCOL getProtocol() {
        return PROTOCOL.POP3;
    }

    @Override
    public void send(Message message, Address[] recipients) throws MessagingException {
        throw new MessagingException("POP3 connection does not support sending messages. Use SMTP connection for sending emails.");
    }
}
