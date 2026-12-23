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


public class SMTPConnection implements Connection {
    /**
     * Email Connection .
     */
    private final Configuration<String> config;

    private Session session;
    private Transport transport;
    private String username;
    private String password;

    private String id;

    public SMTPConnection(Configuration<String> properties) throws ApplicationException {
        this.config = properties;

        this.init();
    }

    private void init() throws ApplicationException {
        this.id = java.util.UUID.randomUUID().toString().replace("-", "");

        this.username = this.config.get("mail.smtp.username");
        this.password = this.config.get("mail.smtp.password");
        Properties props = buildSessionProperties(this.config, this.username);
        String auth = props.getProperty("mail.smtp.auth", "false");

        if ("true".equalsIgnoreCase(auth)) {
            jakarta.mail.Authenticator authenticator = new jakarta.mail.Authenticator() {
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    return new PasswordAuthentication(username, password);
                }
            };

            this.session = Session.getInstance(props, authenticator);
        } else {
            this.session = Session.getInstance(props);
        }

        try {
            this.transport = this.session.getTransport("smtp");
            this.transport.connect();
        } catch (MessagingException e) {
            throw new ApplicationException(e.getMessage(), e);
        }
    }

    static Properties buildSessionProperties(Configuration<String> cfg, String defaultUsername) {
        // Use a dedicated Properties instance; never mutate JVM-wide System.getProperties().
        Properties props = new Properties();
        boolean startTls = Boolean.parseBoolean(cfg.get("mail.smtp.starttls.enable"));
        String socketFactoryPort = cfg.get("mail.smtp.socketFactory.port");

        // Enforce server certificate hostname verification to prevent TLS MITM.
        props.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        props.setProperty("mail.smtps.ssl.checkserveridentity", "true");

        if (startTls) {
            props.setProperty("mail.smtp.starttls.enable", "true");
            props.setProperty("mail.smtp.starttls.required", "true");
            if (socketFactoryPort != null && !socketFactoryPort.trim().isEmpty()) {
                props.setProperty("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory");
                props.setProperty("mail.smtp.socketFactory.fallback", "false");
                props.setProperty("mail.smtp.socketFactory.port", socketFactoryPort.trim());
            }
        }

        String host = cfg.get("mail.smtp.host");
        String port = cfg.get("mail.smtp.port");
        String auth = cfg.get("mail.smtp.auth");
        String from = cfg.get("mail.smtp.from");

        String effectiveFrom = (from != null && !from.isEmpty()) ? from : (defaultUsername != null ? defaultUsername : "");
        props.setProperty("mail.smtp.from", effectiveFrom);
        props.setProperty("mail.smtp.host", (host == null || host.isEmpty()) ? "localhost" : host);
        props.setProperty("mail.smtp.port", (port == null || port.isEmpty()) ? "25" : port);
        props.setProperty("mail.smtp.auth", (auth == null || auth.isEmpty()) ? "false" : auth);
        return props;
    }

    public Transport getTransport() throws ApplicationException {
        if (!this.transport.isConnected()) {
            try {
                this.transport.connect();
            } catch (MessagingException e) {
                throw new ApplicationException(e.getMessage(), e);
            }
        }

        return this.transport;
    }

    /* (non-Javadoc)
     * @see org.mover.system.mail.Connection#getSession()
     */
    @Override
	public Session getSession() {
        return this.session;
    }

    /* (non-Javadoc)
     * @see org.mover.system.mail.Connection#Available()
     */
    @Override
	public boolean available() {
        return this.transport.isConnected();
    }


    @Override
	public void close() throws MessagingException {
        if (this.available())
            this.transport.close();
    }

    public void send(Message message, Address[] allRecipients)
            throws MessagingException {
        this.transport.sendMessage(message, allRecipients);
    }

    public void send(Message message)
            throws MessagingException {
        Transport.send(message);
    }

    /* (non-Javadoc)
     * @see org.mover.system.mail.Connection#getId()
     */
    @Override
	public String getId() {
        return id;
    }

    @Override
	public PROTOCOL getProtocol() {
        return PROTOCOL.SMTP;
    }
}
