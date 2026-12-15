/*
 * Copyright (c) 2004-2026 Universidade do Porto - Faculdade de Engenharia
 * Laboratório de Sistemas e Tecnologia Subaquática (LSTS)
 * All rights reserved.
 * Rua Dr. Roberto Frias s/n, sala I203, 4200-465 Porto, Portugal
 *
 * This file is part of Neptus, Command and Control Framework.
 *
 * Commercial Licence Usage
 * Licencees holding valid commercial Neptus licences may use this file
 * in accordance with the commercial licence agreement provided with the
 * Software or, alternatively, in accordance with the terms contained in a
 * written agreement between you and Universidade do Porto. For licensing
 * terms, conditions, and further information contact lsts@fe.up.pt.
 *
 * Modified European Union Public Licence - EUPL v.1.1 Usage
 * Alternatively, this file may be used under the terms of the Modified EUPL,
 * Version 1.1 only (the "Licence"), appearing in the file LICENSE.md
 * included in the packaging of this file. You may not use this work
 * except in compliance with the Licence. Unless required by applicable
 * law or agreed to in writing, software distributed under the Licence is
 * distributed on an "AS IS" basis, WITHOUT WARRANTIES OR CONDITIONS OF
 * ANY KIND, either express or implied. See the Licence for the specific
 * language governing permissions and limitations at
 * https://github.com/LSTS/neptus/blob/develop/LICENSE.md
 * and http://ec.europa.eu/idabc/eupl.html.
 *
 * For more information please see <http://lsts.fe.up.pt/neptus>.
 *
 * Author: pdias
 * 14/01/2016
 */
package pt.lsts.neptus.util.logdownload;

import java.awt.Component;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseListener;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;

import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPopupMenu;
import javax.swing.SwingUtilities;

import org.apache.commons.lang.StringUtils;

import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.KeyPair;

import pt.lsts.imc.EntityState;
import pt.lsts.imc.IMCMessage;
import pt.lsts.neptus.NeptusLog;
import pt.lsts.neptus.comm.manager.imc.EntitiesResolver;
import pt.lsts.neptus.comm.manager.imc.ImcSystem;
import pt.lsts.neptus.comm.manager.imc.ImcSystemsHolder;
import pt.lsts.neptus.comm.ssh.SSHConnectionDialog;
import pt.lsts.neptus.ftp.FtpDownloader;
import pt.lsts.neptus.ftp.SftpDownloader;
import pt.lsts.neptus.ftp.SftpDownloader.LoginFailure;
import pt.lsts.neptus.i18n.I18n;
import pt.lsts.neptus.loader.NeptusMain;
import pt.lsts.neptus.messages.listener.MessageInfo;
import pt.lsts.neptus.messages.listener.MessageListener;
import pt.lsts.neptus.mra.NeptusMRA;
import pt.lsts.neptus.util.GuiUtils;
import pt.lsts.neptus.util.conf.ConfigFetch;
import pt.lsts.neptus.util.conf.GeneralPreferences;
import pt.lsts.neptus.util.llf.LogUtils;
import pt.lsts.neptus.util.llf.LogUtils.LogValidity;

/**
 * @author pdias
 *
 */
class LogsDownloaderWorkerUtil {

    /** The scheme of the SFTP service announced by the systems (e.g. "sftp://lsts@10.0.10.210:22/") */
    static final String SFTP_SCHEME = "sftp";
    static final String FTP_SCHEME = "ftp";
    /** The prefix (case insensitive) of the keys tried first when the private key preference is a folder */
    private static final String SFTP_KEY_NAME_PREFIX = "lsts";

    /** Private key path to passphrase of the encrypted SFTP private keys, kept only in runtime (not saved to disk) */
    private static final Map<String, String> sftpKeyPassphrases = new ConcurrentHashMap<>();
    /** Private key paths found in the keys folder whose passphrase the user did not give (not asked again) */
    private static final Set<String> sftpKeyPassphrasesDeclined = ConcurrentHashMap.newKeySet();
    private static final Object SFTP_KEY_PASSPHRASE_ASK_LOCK = new Object();

    /**
     * Server ("sftp://host:port" or "ftp://host:port") to {username, password} given by the user, kept only in
     * runtime (not saved to disk)
     */
    private static final Map<String, String[]> keptCredentials = new ConcurrentHashMap<>();

    /**
     * Logins (see {@link FtpDownloader#getLoginUri()}) refused or not reachable on the other servers of a system
     * done like the main one (see {@link #getOrRenewFtpDownloader(String, LinkedHashMap, String, int, URI, String,
     * boolean, ConnectionProgress)}), the server is taken as not existing and the login is not tried again (until
     * forgotten with {@link #forgetServerNotFound(String)})
     */
    private static final Set<String> serversNotFound = ConcurrentHashMap.newKeySet();

    /** Where the last login URI (no password) that worked for each system server is kept */
    private static final String LAST_LOGIN_PROPERTIES_FILE = ".cache/db/logs-downloader-login.properties";
    private static final Object LAST_LOGIN_LOCK = new Object();
    private static Properties lastLoginProperties = null;
    private static File lastLoginPropertiesFile = null;

    /**
     * Progress of the connection attempts, to show to the user and to let him cancel them.
     */
    interface ConnectionProgress {
        /**
         * @param text the attempt being done
         */
        void note(String text);

        /**
         * @return if the user cancelled (no more attempts are made)
         */
        boolean isCanceled();

        /**
         * @return the parent window for the dialogs (e.g. private key passphrases) or {@code null} if the user is
         *         not to be asked (e.g. automatic requests)
         */
        default Window getDialogParent() {
            return null;
        }
    }

    /** To avoid instantiation */
    private LogsDownloaderWorkerUtil() {
    }

    /**
     * Gets the IP for CAM CPU from the main CPU IP + 3 in the last byte.
     * 
     * @param mainHost This is and IPv4 of the main CPU.
     * @return The CAM CPU IP or empty on error.
     */
    static String getCameraHost(String mainHost) {
        return getCameraHostWorker(mainHost, 3);
    }

    static String getCameraHost2(String mainHost) {
        return getCameraHostWorker(mainHost, 2);
    }

    private static String getCameraHostWorker(String mainHost, int offset) {
        String cameraHost = null;
        try {
            String[] parts = mainHost.split("\\.");
            parts[3] = "" + (Integer.parseInt(parts[3]) + offset);
            cameraHost = StringUtils.join(parts, ".");
        }
        catch (Exception oops) {
            NeptusLog.pub().error("Could not get camera host string: " + oops.getClass().getSimpleName(), oops);
            cameraHost = "";
        }
        catch (Error oops) {
            NeptusLog.pub().error("Could not get camera host string: " + oops.getClass().getSimpleName(), oops);
            cameraHost = "";
        }

        return cameraHost;
    }

    /**
     * Creates a {@link ScheduledThreadPoolExecutor} for use on {@link LogsDownloaderWorker}.
     * 
     * @param caller
     * @return
     */
    static ScheduledThreadPoolExecutor createThreadPool(LogsDownloaderWorker caller) {
        ScheduledThreadPoolExecutor ret = (ScheduledThreadPoolExecutor) Executors.newScheduledThreadPool(4, new ThreadFactory() {
            private ThreadGroup group;
            private long count = 0;
            {
                group = Thread.currentThread().getThreadGroup();
            }
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(group, r);
                t.setName(caller.getClass().getSimpleName() + "::"
                        + Integer.toHexString(caller.hashCode()) + "::" + count++);
                t.setDaemon(true);
                return t;
            }
        });
        
        return ret;
    }

    /**
     * Creates a message listener for {@link EntityState} for {@link LogsDownloaderWorker}. When the camera CPU
     * is turned on, its server is tried again (see {@link #forgetServerNotFound(String)}).
     * 
     * @param worker
     * @param cameraButton
     * @return
     */
    static MessageListener<MessageInfo, IMCMessage> createEntityStateMessageListener(LogsDownloaderWorker worker,
            JButton cameraButton) {
        return new MessageListener<MessageInfo, IMCMessage>() {
            @Override
            public void onMessage(MessageInfo info, IMCMessage msg) {
                if (msg.getAbbrev().equals("EntityState")) {
                    // we need to check for the source match
                    int srcIdNumber = msg.getSrc();
                    ImcSystem sys = ImcSystemsHolder.lookupSystem(srcIdNumber);
                    if (sys != null && worker.getLogLabel().equalsIgnoreCase(sys.getName())) {
                        EntityState est = (EntityState) msg;
                        String entityName = EntitiesResolver.resolveName(worker.getLogLabel(), (int) msg.getSrcEnt());
                        if (entityName != null && LogsDownloaderWorker.CAMERA_CPU_LABEL.equalsIgnoreCase(entityName)) {
                            String descStateCode = est.getDescription();
                            // Testing for active state code (also for the translated string)
                            if (descStateCode != null
                                    && ("active".equalsIgnoreCase(descStateCode.trim()) || I18n.text("active")
                                            .equalsIgnoreCase(descStateCode.trim()))) {
                                if (cameraButton.getBackground() != LogsDownloaderWorker.CAM_CPU_ON_COLOR)
                                    forgetServerNotFound(worker.getHostFor(LogsDownloaderWorker.SERVER_CAM));
                                cameraButton.setBackground(LogsDownloaderWorker.CAM_CPU_ON_COLOR);
                            }
                            else {
                                cameraButton.setBackground(null);
                            }
                        }
                    }
                }
            }
        };
    }

    /**
     * Creates a {@link MouseListener} to open the selected log folder in MRA.
     * 
     * @param worker
     * @param logFolderList
     * @return
     */
    static MouseAdapter createOpenLogInMRAMouseListener(LogsDownloaderWorker worker, LogFolderInfoList logFolderList) {
        return new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getButton() == MouseEvent.BUTTON3) {
                    // Test if log can be opened in MRA, and open it

                    final String baseFxPath = worker.getDirBaseToStoreFiles() + "/" + worker.getLogLabel() + "/"
                            + logFolderList.getSelectedValue() + "/";
                    File logFolder = new File(baseFxPath);
                    LogValidity isLogOkForOpening = LogUtils.isValidLSFSource(logFolder);

                    JPopupMenu popup = new JPopupMenu();
                    JMenuItem jm = popup.add(I18n.text("Open this log in MRA"));
                    if (isLogOkForOpening == LogValidity.VALID) {
                        File log = LogUtils.getValidLogFileFromLogFolder(logFolder);
                        jm.addActionListener(new ActionListener() {
                            @Override
                            public void actionPerformed(ActionEvent e) {
                                Thread t = new Thread(LogsDownloaderWorker.class.getSimpleName() + " :: MRA Openner") {
                                    public void run() {
                                        JFrame mra = new NeptusMRA();
                                        mra.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
                                        NeptusMain.wrapMainApplicationWindowWithCloseActionWindowAdapter(mra);
                                        ((NeptusMRA) mra).getMraFilesHandler().openLog(log);
                                    };
                                };
                                t.setDaemon(true);
                                t.start();
                            }
                        });
                    }
                    else {
                        jm.setEnabled(false);
                    }
                    
                    popup.show((Component)e.getSource(), e.getX(), e.getY());
                }
            }
        };
    }

    /**
     * Gets the clientFtp with the connection renewed or create a new one connected. This is based on the key
     * (serverKey) and at the end stores in the ftpDownloaders.
     * 
     * If not connected:
     * <ul>
     * <li>with an SFTP URI (announced by the system, the last login that worked or the port chosen by the user),
     * tries SFTP with the credentials given in runtime for that server and then with the private keys
     * ({@link #getUsableSftpKeys()}) for the URI username. If the server on the SFTP URI port is not an SSH one,
     * goes to FTP on that port. If the login fails and ftpFallback, goes to FTP;</li>
     * <li>FTP with the credentials given in runtime for the server and then anonymous.</li>
     * </ul>
     * If all logins are refused or the user cancels (on the progress), the returned client is not connected (see
     * {@link #loginAskingUser}).
     * 
     * The other servers (e.g. {@link LogsDownloaderWorker#SERVER_CAM}) are logged in with the same protocol, port
     * and login of the main one (that has to be connected), once: if refused or not reachable, the server is taken
     * as not existing and not tried again (see {@link #forgetServerNotFound(String)}). The SFTP URI and FTP
     * fallback are only for the main server.
     * 
     * @param serverKey
     * @param ftpDownloaders
     * @param host the FTP host
     * @param port the FTP port
     * @param sftpUri the SFTP URI (e.g. "sftp://lsts@10.0.10.210:22/"), {@code null} for FTP only
     * @param systemName the system name, for the login dialogs and the last login cache
     * @param ftpFallback if FTP is tried when the SFTP login fails (if not, the not connected SFTP client is
     *            returned for the user to choose)
     * @param progress to show the attempts and cancel them (can be {@code null})
     * @return
     * @throws Exception if not able to connect to the FTP
     */
    static FtpDownloader getOrRenewFtpDownloader(String serverKey, LinkedHashMap<String, FtpDownloader> ftpDownloaders,
            String host, int port, URI sftpUri, String systemName, boolean ftpFallback, ConnectionProgress progress)
            throws Exception {
        FtpDownloader ftpDwnldr = LogsDownloaderWorker.SERVER_MAIN.equals(serverKey)
                ? getOrRenewFtpDownloader(ftpDownloaders.get(serverKey), host, port, sftpUri, systemName, serverKey,
                        ftpFallback, progress)
                : getOrRenewLikeMain(ftpDownloaders.get(serverKey),
                        ftpDownloaders.get(LogsDownloaderWorker.SERVER_MAIN), host, systemName, serverKey, progress);
        ftpDownloaders.put(serverKey, ftpDwnldr); // Even if null is added
        return ftpDwnldr;
    }

    /**
     * Logs in the server on the host with the same protocol, port and login of the main client (see
     * {@link #getOrRenewFtpDownloader(String, LinkedHashMap, String, int, URI, String, boolean,
     * ConnectionProgress)}). Its client is reused if alive and with that login.
     *
     * @return the connected client
     * @throws IOException if the main client is not connected, or the login was refused, not reachable or done
     *             before with no success (see {@link #serversNotFound})
     */
    private static FtpDownloader getOrRenewLikeMain(FtpDownloader clientFtp, FtpDownloader mainClient, String host,
            String systemName, String serverKey, ConnectionProgress progress) throws Exception {
        if (mainClient == null || !mainClient.isConnected())
            throw new IOException("Main server not connected to know the login for '" + serverKey + "'");

        FtpDownloader like = mainClient.newLike(host);
        String loginUri = like.getLoginUri();
        if (clientFtp != null) {
            if (loginUri.equals(clientFtp.getLoginUri()) && clientFtp.isAlive())
                return clientFtp;
            closeQuietly(clientFtp);
        }
        if (serversNotFound.contains(loginUri))
            throw new IOException("Not found before with " + loginUri);
        if (isCanceled(progress))
            throw new IOException("Cancelled");

        note(progress, I18n.textf("%name: %login", getCredentialsName(systemName, serverKey), getLoginText(like)));
        boolean loggedIn;
        try {
            loggedIn = like.renewClient();
        }
        catch (Exception e) {
            loggedIn = false;
            NeptusLog.pub().debug(e);
        }
        if (!loggedIn) {
            serversNotFound.add(loginUri);
            closeQuietly(like);
            NeptusLog.pub().info("No '" + serverKey + "' server for '" + systemName + "' with " + loginUri
                    + " (like the main one), not tried again");
            throw new IOException("Not found with " + loginUri);
        }
        return like;
    }

    /**
     * Forgets the other servers (e.g. the camera CPU) on the host taken as not existing, for them to be tried
     * again (e.g. when the camera CPU is turned on).
     *
     * @param host
     */
    static void forgetServerNotFound(String host) {
        if (host == null || host.isEmpty())
            return;
        serversNotFound.removeIf(uri -> {
            try {
                return host.equalsIgnoreCase(new URI(uri).getHost());
            }
            catch (URISyntaxException e) {
                return true;
            }
        });
    }

    private static FtpDownloader getOrRenewFtpDownloader(FtpDownloader clientFtp, String host, int port,
            URI sftpUri, String systemName, String serverKey, boolean ftpFallback, ConnectionProgress progress)
            throws Exception {
        if (clientFtp != null) {
            boolean sftpClient = clientFtp instanceof SftpDownloader;
            // Only reused on its server (e.g. not if the system changed, its login is not used on other), and an
            // FTP client from a fallback is not reused when the user asks (SFTP is tried again)
            boolean ftpOnSftpPort = !sftpClient && sftpUri != null
                    && isSameServer(clientFtp, sftpUri.getHost(), getSftpPort(sftpUri));
            boolean reusable = isClientFor(clientFtp, host, port, sftpUri)
                    && (sftpClient || sftpUri == null || ftpFallback || ftpOnSftpPort);
            if (reusable && clientFtp.isAlive())
                return clientFtp;
            closeQuietly(clientFtp);
        }

        String name = getCredentialsName(systemName, serverKey);
        if (sftpUri != null) {
            SftpDownloader sftp = loginWithSftp(sftpUri, name, progress);
            if (sftp.getLastLoginFailure() == LoginFailure.NOT_SSH && !isCanceled(progress))
                return loginWithFtp(sftpUri.getHost(), getSftpPort(sftpUri), name, progress);
            if (sftp.isConnected() || isCanceled(progress) || !ftpFallback)
                return sftp;
        }

        return loginWithFtp(host, port, name, progress);
    }

    /**
     * @return if the client is for the host and port (its login is only to be used on its server)
     */
    private static boolean isSameServer(FtpDownloader client, String host, int port) {
        return client.getHost() != null && client.getHost().equalsIgnoreCase(host) && client.getPort() == port;
    }

    /**
     * @return if the client is for the server: an SFTP one for the SFTP URI host and port, an FTP one for the host
     *         and port or for the SFTP URI ones (if that port is FTP, see {@link LoginFailure#NOT_SSH})
     */
    private static boolean isClientFor(FtpDownloader client, String host, int port, URI sftpUri) {
        boolean onSftpUri = sftpUri != null && isSameServer(client, sftpUri.getHost(), getSftpPort(sftpUri));
        if (client instanceof SftpDownloader)
            return onSftpUri;
        return onSftpUri || isSameServer(client, host, port);
    }

    private static void closeQuietly(FtpDownloader client) {
        try {
            client.close();
        }
        catch (Exception e) {
            NeptusLog.pub().debug(e);
        }
    }

    /**
     * Logs in by SFTP, if the server on the URI port is an SSH one ({@link SftpDownloader#checkIsSshServer()}),
     * with the credentials given in runtime for the server (the user choice, e.g. with {@link #changeLogin}) and
     * then with the private keys for the URI username (skipped if the server does not answer).
     *
     * @return the client, not connected if the login failed (see {@link SftpDownloader#getLastLoginFailure()})
     */
    private static SftpDownloader loginWithSftp(URI sftpUri, String name,
            ConnectionProgress progress) throws Exception {
        String host = sftpUri.getHost();
        int port = getSftpPort(sftpUri);
        String username = sftpUri.getUserInfo();

        note(progress, I18n.textf("%name: SFTP %host:%port", name, host, port));
        SftpDownloader server = newSftpDownloader(sftpUri, username, null, null);
        if (!server.checkIsSshServer())
            return server;
        if (progress != null && progress.getDialogParent() != null)
            askSftpKeyPassphrasesIfNeeded(progress.getDialogParent(), true);

        String[] kept = keptCredentials.get(getCredentialsKey(SFTP_SCHEME, host, port));
        if (kept != null && !isCanceled(progress)) {
            note(progress, I18n.textf("%name: SFTP %user@%host:%port", name, kept[0], host, port));
            SftpDownloader sftp = newSftpDownloader(sftpUri, kept[0], kept[1], null);
            if (sftp.renewClient() || sftp.getLastLoginFailure() == LoginFailure.UNREACHABLE)
                return sftp;
        }

        LinkedHashMap<File, String> keys = getUsableSftpKeys();
        if (username != null && !username.isEmpty() && !keys.isEmpty() && !isCanceled(progress)) {
            note(progress, I18n.textf("%name: SFTP %user@%host:%port (private keys)", name, username, host, port));
            SftpDownloader sftp = newSftpDownloader(sftpUri, username, null, keys);
            sftp.renewClient();
            return sftp;
        }

        return newSftpDownloader(sftpUri, username, null, null); // Not connected
    }

    /**
     * Asks the user for other credentials for the server (SFTP if sftpUri, else FTP), even if already logged in.
     * If the login succeeds, the client replaces the one in the ftpDownloaders (closed), the credentials are kept
     * in runtime (tried first on the next logins, see {@link #loginWithSftp}) and the login is remembered. If the
     * user cancels, nothing changes.
     *
     * @param serverKey
     * @param ftpDownloaders
     * @param host the FTP host
     * @param port the FTP port
     * @param sftpUri the SFTP URI ({@code null} for FTP)
     * @param systemName the system name, for the login dialogs and the last login cache
     * @param parent the parent window for the dialogs
     * @param progress to show the attempts (can be {@code null})
     * @return the connected client or {@code null} if cancelled
     */
    static FtpDownloader changeLogin(String serverKey, LinkedHashMap<String, FtpDownloader> ftpDownloaders,
            String host, int port, URI sftpUri, String systemName, Window parent, ConnectionProgress progress) {
        String name = getCredentialsName(systemName, serverKey);
        FtpDownloader client;
        try {
            boolean sftp = sftpUri != null;
            SftpDownloader server = sftp ? newSftpDownloader(sftpUri, null, null, null) : null;
            if (server != null && !server.checkIsSshServer()
                    && server.getLastLoginFailure() == LoginFailure.NOT_SSH) {
                sftp = false;
                host = sftpUri.getHost();
                port = getSftpPort(sftpUri);
            }
            if (sftp) {
                client = askSftpCredentials(sftpUri, name, parent, progress);
            }
            else {
                client = askFtpCredentials(host, port, name, parent, progress);
            }
        }
        catch (Exception e) {
            NeptusLog.pub().info("Login change for '" + name + "' not done: " + e.getMessage());
            client = null;
        }
        if (client == null)
            return null;

        FtpDownloader old = ftpDownloaders.put(serverKey, client);
        if (old != null && old != client)
            closeQuietly(old);
        rememberLogin(name, client);
        return client;
    }

    /**
     * Asks the user for the server host and port and the credentials (for a server given by the user, see
     * {@link LogsDownloaderWorker#setManualTarget(boolean)}), even if already logged in. The port is tried by SFTP
     * if an SSH server (with no password, with the private keys), else by FTP (with no user, anonymous). Asks again until the login succeeds or the user
     * cancels. If the login succeeds, the client replaces the one in the ftpDownloaders (closed), the credentials
     * are kept in runtime and the login is remembered. If the user cancels, nothing changes.
     *
     * @param serverKey
     * @param ftpDownloaders
     * @param host the host to show first
     * @param port the port to show first
     * @param sftpUri the SFTP URI in use, for the user to show first ({@code null} if none)
     * @param systemName the system name, for the login dialogs and the last login cache
     * @param parent the parent window for the dialogs
     * @param progress to show the attempts (can be {@code null})
     * @return the connected client (its host and port are the ones chosen) or {@code null} if cancelled
     */
    static FtpDownloader changeTarget(String serverKey, LinkedHashMap<String, FtpDownloader> ftpDownloaders,
            String host, int port, URI sftpUri, String systemName, Window parent, ConnectionProgress progress) {
        String name = getCredentialsName(systemName, serverKey);
        String username = sftpUri != null ? sftpUri.getUserInfo() : null;
        FtpDownloader client = null;
        try {
            while (client == null) {
                String[] ret = showTargetDialog(I18n.textf("Login %system", name), host, port, username, parent);
                if (ret == null)
                    return null;
                host = ret[0];
                username = ret[1];
                port = Integer.parseInt(ret[3]);
                String[] credentials = { ret[1], ret[2] };

                URI uri = new URI(SFTP_SCHEME, null, host, port, "/", null, null);
                SftpDownloader server = newSftpDownloader(uri, ret[1], null, null);
                note(progress, I18n.textf("%name: %host:%port", name, host, port));
                if (server.checkIsSshServer()) {
                    boolean withKeys = ret[2].isEmpty();
                    if (withKeys)
                        askSftpKeyPassphrasesIfNeeded(parent, true);
                    note(progress, withKeys
                            ? I18n.textf("%name: SFTP %user@%host:%port (private keys)", name, ret[1], host, port)
                            : I18n.textf("%name: SFTP %user@%host:%port", name, ret[1], host, port));
                    SftpDownloader sftp = withKeys ? newSftpDownloader(uri, ret[1], null, getUsableSftpKeys())
                            : newSftpDownloader(uri, ret[1], ret[2], null);
                    if (sftp.renewClient()) {
                        if (!withKeys)
                            keptCredentials.put(getCredentialsKey(SFTP_SCHEME, host, port), credentials);
                        client = sftp;
                    }
                    else {
                        showLoginRefused(I18n.textf("Login %system", name), sftp, ret[1], parent, progress);
                    }
                }
                else if (server.getLastLoginFailure() == LoginFailure.NOT_SSH) {
                    note(progress, I18n.textf("%name: FTP %user@%host:%port", name, ret[1], host, port));
                    FtpDownloader ftp = new FtpDownloader(host, port, false);
                    boolean loggedIn = ret[1].isEmpty() ? ftp.renewClient() : ftp.renewClient(ret[1], ret[2]);
                    if (loggedIn) {
                        if (!ret[1].isEmpty())
                            keptCredentials.put(getCredentialsKey(FTP_SCHEME, host, port), credentials);
                        client = ftp;
                    }
                    else {
                        showLoginRefused(I18n.textf("Login %system", name), ftp,
                                ret[1].isEmpty() ? FtpDownloader.ANONYMOUS_USERNAME : ret[1], parent, progress);
                    }
                }
                else {
                    showLoginRefused(I18n.textf("Login %system", name), server, ret[1], parent, progress);
                }
            }
        }
        catch (Exception e) {
            NeptusLog.pub().info("Login change for '" + name + "' not done: " + e.getMessage());
            return null;
        }

        FtpDownloader old = ftpDownloaders.put(serverKey, client);
        if (old != null && old != client)
            closeQuietly(old);
        rememberLogin(name, client);
        return client;
    }

    /**
     * @return the client protocol, user, host and port to show (e.g. "SFTP lsts@10.0.10.210:22"), never the
     *         password
     */
    static String getLoginText(FtpDownloader client) {
        try {
            URI uri = new URI(client.getLoginUri());
            String user = uri.getUserInfo();
            return uri.getScheme().toUpperCase() + " " + (user == null || user.isEmpty() ? "" : user + "@")
                    + uri.getHost() + ":" + uri.getPort();
        }
        catch (URISyntaxException e) {
            return client.getHost() + ":" + client.getPort();
        }
    }

    /**
     * Logs in by FTP with the credentials given in runtime for the server and then anonymous.
     * 
     * @return the client, not connected if the login was refused
     * @throws Exception if not able to connect to the FTP
     */
    private static FtpDownloader loginWithFtp(String host, int port, String name, ConnectionProgress progress)
            throws Exception {
        String[] kept = keptCredentials.get(getCredentialsKey(FTP_SCHEME, host, port));
        if (kept != null && !isCanceled(progress)) {
            note(progress, I18n.textf("%name: FTP %user@%host:%port", name, kept[0], host, port));
            FtpDownloader ftp = new FtpDownloader(host, port, false);
            if (ftp.renewClient(kept[0], kept[1]))
                return ftp;
        }

        FtpDownloader ftp = new FtpDownloader(host, port, false);
        if (isCanceled(progress))
            return ftp;
        note(progress, I18n.textf("%name: FTP %host:%port (anonymous)", name, host, port));
        ftp.renewClient();
        return ftp;
    }

    /**
     * For when {@link #getOrRenewFtpDownloader} did not connect, on user actions:
     * <ul>
     * <li>if SFTP was tried, asks the SFTP credentials (unless the server did not answer). If not logged in and
     * ftpFallback, informs the user and asks if FTP is to be used (SFTP is tried again on the next user
     * request);</li>
     * <li>if the FTP refused the login, asks the FTP credentials.</li>
     * </ul>
     * Asks until the login succeeds or the user cancels (on the dialogs or on the progress). The credentials are
     * kept for the server only in runtime (not saved to disk). At the end the client is stored in the
     * ftpDownloaders.
     * 
     * @param serverKey the server of the system ({@link LogsDownloaderWorker#SERVER_MAIN} or
     *            {@link LogsDownloaderWorker#SERVER_CAM})
     * @param ftpDownloaders
     * @param notConnected the client not connected from {@link #getOrRenewFtpDownloader}
     * @param host the FTP host
     * @param port the FTP port
     * @param sftpUri the SFTP URI used ({@code null} if FTP only)
     * @param systemName the system name, for the login dialogs and the last login cache
     * @param ftpFallback if FTP (host and port) can be used when the SFTP login is not done
     * @param parent the parent window for the dialogs
     * @param progress to show the attempts and cancel them (can be {@code null})
     * @return the connected client
     * @throws Exception if not logged in
     */
    static FtpDownloader loginAskingUser(String serverKey, LinkedHashMap<String, FtpDownloader> ftpDownloaders,
            FtpDownloader notConnected, String host, int port, URI sftpUri, String systemName, boolean ftpFallback,
            Window parent, ConnectionProgress progress) throws Exception {
        String name = getCredentialsName(systemName, serverKey);
        FtpDownloader client = notConnected;

        if (notConnected instanceof SftpDownloader && sftpUri != null) {
            boolean unreachable = ((SftpDownloader) notConnected).getLastLoginFailure() == LoginFailure.UNREACHABLE;
            client = unreachable ? null : askSftpCredentials(sftpUri, name, parent, progress);
            if (client == null) {
                if (!ftpFallback)
                    throw new IOException("SFTP login to '" + name + "' on " + sftpUri.getHost() + ":"
                            + getSftpPort(sftpUri) + (unreachable ? " did not answer" : " not done"));
                if (isCanceled(progress) || !askToUseFtp(name, sftpUri, unreachable, host, port, parent))
                    throw new IOException("SFTP login to '" + name + "' failed and FTP not chosen");
                client = loginWithFtp(host, port, name, progress);
            }
        }

        if (!client.isConnected())
            client = askFtpCredentials(client.getHost(), client.getPort(), name, parent, progress);

        ftpDownloaders.put(serverKey, client);
        return client;
    }

    /**
     * Asks the SFTP credentials until logged in.
     * 
     * @return the connected client or {@code null} if cancelled
     */
    private static SftpDownloader askSftpCredentials(URI sftpUri, String name, Window parent,
            ConnectionProgress progress) throws Exception {
        String host = sftpUri.getHost();
        int port = getSftpPort(sftpUri);
        String credentialsKey = getCredentialsKey(SFTP_SCHEME, host, port);
        String[] kept = keptCredentials.get(credentialsKey);
        String username = kept != null ? kept[0] : sftpUri.getUserInfo();
        while (!isCanceled(progress)) {
            String[] ret = showLoginDialog(I18n.textf("SFTP Login %system", name), host, port, username, parent);
            if (ret == null)
                return null;

            note(progress, I18n.textf("%name: SFTP %user@%host:%port", name, ret[0], host, port));
            SftpDownloader sftp = newSftpDownloader(sftpUri, ret[0], ret[1], null);
            if (sftp.renewClient()) {
                keptCredentials.put(credentialsKey, ret);
                return sftp;
            }
            showLoginRefused(I18n.textf("SFTP Login %system", name), sftp, ret[0], parent, progress);
            username = ret[0];
        }
        return null;
    }

    /**
     * Asks the FTP credentials until logged in.
     * 
     * @return the connected client
     * @throws Exception if cancelled or not able to connect
     */
    private static FtpDownloader askFtpCredentials(String host, int port, String name, Window parent,
            ConnectionProgress progress) throws Exception {
        String credentialsKey = getCredentialsKey(FTP_SCHEME, host, port);
        String[] kept = keptCredentials.get(credentialsKey);
        URI last = getLastLoginUri(name);
        String username = kept != null ? kept[0]
                : last != null && FTP_SCHEME.equalsIgnoreCase(last.getScheme()) ? last.getUserInfo() : null;
        while (true) {
            if (isCanceled(progress))
                throw new IOException("Connection cancelled for '" + name + "'");
            String[] ret = showLoginDialog(I18n.textf("FTP Login %system", name), host, port, username, parent);
            if (ret == null)
                throw new IOException("FTP login cancelled for '" + name + "'");

            note(progress, I18n.textf("%name: FTP %user@%host:%port", name, ret[0], host, port));
            FtpDownloader ftp = new FtpDownloader(host, port, false);
            if (ftp.renewClient(ret[0], ret[1])) {
                keptCredentials.put(credentialsKey, ret);
                return ftp;
            }
            showLoginRefused(I18n.textf("FTP Login %system", name), ftp, ret[0], parent, progress);
            username = ret[0];
        }
    }

    /**
     * Informs the user that the SFTP login failed and asks if FTP is to be used (in the EDT).
     * 
     * @return if FTP is to be used
     */
    private static boolean askToUseFtp(String name, URI sftpUri, boolean unreachable, String host, int port,
            Window parent) {
        String reason = unreachable ? I18n.textf("%uri did not answer.", sftpUri)
                : I18n.textf("Could not log in to %uri.", sftpUri);
        String message = reason + "\n" + I18n.textf("Try to download the logs of %name by FTP (%host:%port)?", name,
                host, port);
        boolean[] result = new boolean[1];
        Runnable show = () -> result[0] = JOptionPane.showConfirmDialog(parent, message,
                I18n.textf("SFTP Login %system", name), JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE) == JOptionPane.YES_OPTION;
        if (!runInEdt(show, "Error asking to use FTP for '" + name + "'"))
            return false;
        return result[0];
    }

    /**
     * @return the client with the URI path as the logs folder (if only "/", the folder the login lands on, like
     *         the FTP server root)
     */
    private static SftpDownloader newSftpDownloader(URI sftpUri, String username, String password,
            Map<File, String> keys) throws Exception {
        String path = sftpUri.getPath();
        return new SftpDownloader(sftpUri.getHost(), getSftpPort(sftpUri), path == null ? "" : path, username,
                password, keys);
    }

    /**
     * @return the port of the SFTP URI ({@value SftpDownloader#DEFAULT_SFTP_PORT} if none)
     */
    static int getSftpPort(URI sftpUri) {
        return sftpUri.getPort() > 0 ? sftpUri.getPort() : SftpDownloader.DEFAULT_SFTP_PORT;
    }

    /**
     * @return the key for the {@link #keptCredentials}
     */
    private static String getCredentialsKey(String scheme, String host, int port) {
        return scheme + "://" + host + ":" + port;
    }

    private static void note(ConnectionProgress progress, String text) {
        if (progress != null)
            progress.note(text);
    }

    private static boolean isCanceled(ConnectionProgress progress) {
        return progress != null && progress.isCanceled();
    }

    /**
     * @return the last login URI that worked for the system server name (see {@link #getCredentialsName}) or
     *         {@code null} if none
     */
    static URI getLastLoginUri(String name) {
        if (name == null) // System not known yet
            return null;
        synchronized (LAST_LOGIN_LOCK) {
            String value = getLastLoginProperties().getProperty(name);
            if (value == null || value.trim().isEmpty())
                return null;
            try {
                return new URI(value.trim());
            }
            catch (URISyntaxException e) {
                NeptusLog.pub().warn("Ignoring the last login '" + value + "' of '" + name + "': " + e.getMessage());
                return null;
            }
        }
    }

    /**
     * Saves the login URI of the client (no password) as the last that worked for the system server name (see
     * {@link #getCredentialsName}).
     */
    static void rememberLogin(String name, FtpDownloader client) {
        String uri = client.getLoginUri();
        synchronized (LAST_LOGIN_LOCK) {
            Properties properties = getLastLoginProperties();
            if (uri.equals(properties.getProperty(name)))
                return;
            properties.setProperty(name, uri);
            lastLoginPropertiesFile.getParentFile().mkdirs();
            try (OutputStream out = new FileOutputStream(lastLoginPropertiesFile)) {
                properties.store(out, "Logs downloader last login that worked for each system (no passwords)");
            }
            catch (IOException e) {
                NeptusLog.pub().warn("Error saving the last login of '" + name + "': " + e.getMessage());
            }
        }
    }

    /**
     * @return the last logins (empty if the file does not exist yet, it is created on the first save)
     */
    private static Properties getLastLoginProperties() {
        if (lastLoginProperties == null) {
            File file = new File(ConfigFetch.resolvePathBasedOnConfigFile(LAST_LOGIN_PROPERTIES_FILE));
            if (!file.exists()) {
                File testFile = new File(ConfigFetch.resolvePathBasedOnConfigFile("../" + LAST_LOGIN_PROPERTIES_FILE));
                if (testFile.exists())
                    file = testFile;
            }
            lastLoginPropertiesFile = file;
            lastLoginProperties = new Properties();
            if (file.exists()) {
                try (InputStream in = new FileInputStream(file)) {
                    lastLoginProperties.load(in);
                }
                catch (IOException e) {
                    NeptusLog.pub().warn("Error reading the logs downloader last logins from '" + file + "': "
                            + e.getMessage());
                }
            }
        }
        return lastLoginProperties;
    }

    /**
     * Creates a new (not connected) client for a download like the one used for the listing (same protocol,
     * server and login).
     * 
     * @param serverKey
     * @param listingFtp the client used for the listing (can be {@code null}, not used if for other server)
     * @param host the FTP host
     * @param port the FTP port
     * @param sftpUri the SFTP URI of the server ({@code null} if FTP only)
     * @return
     * @throws Exception
     */
    static FtpDownloader createFtpDownloaderLike(String serverKey, FtpDownloader listingFtp, String host, int port,
            URI sftpUri) throws Exception {
        boolean main = LogsDownloaderWorker.SERVER_MAIN.equals(serverKey);
        if (listingFtp != null && (main ? isClientFor(listingFtp, host, port, sftpUri)
                : host.equalsIgnoreCase(listingFtp.getHost())))
            return listingFtp.newLike();
        return new FtpDownloader(host, port, false);
    }

    /**
     * @return the private key files from {@link GeneralPreferences#logsDownloaderSftpPrivateKey}: the file, or if
     *         a folder all its files (not .pub) alphabetically, first the ones whose name starts with
     *         {@value #SFTP_KEY_NAME_PREFIX} (case insensitive). The files that are not private keys (e.g.
     *         known_hosts or config) are left out when loaded (see {@link #loadSftpKey(File)}).
     */
    private static List<File> getSftpKeyFiles() {
        List<File> keys = new ArrayList<>();
        File pref = GeneralPreferences.logsDownloaderSftpPrivateKey;
        if (pref == null)
            return keys;

        if (pref.isFile()) {
            keys.add(pref);
        }
        else if (pref.isDirectory()) {
            File[] files = pref.listFiles(f -> f.isFile() && !f.getName().toLowerCase().endsWith(".pub"));
            if (files != null) {
                Arrays.sort(files, (f1, f2) -> {
                    boolean p1 = f1.getName().toLowerCase().startsWith(SFTP_KEY_NAME_PREFIX);
                    boolean p2 = f2.getName().toLowerCase().startsWith(SFTP_KEY_NAME_PREFIX);
                    if (p1 != p2)
                        return p1 ? -1 : 1;
                    return f1.getName().compareToIgnoreCase(f2.getName());
                });
                keys.addAll(Arrays.asList(files));
            }
        }
        return keys;
    }

    /**
     * For the SFTP private keys ({@link #getSftpKeyFiles()}) that are encrypted and with unknown passphrase, asks
     * it to the user until it decrypts the key or the user cancels. The passphrases are kept only in runtime (not
     * saved to disk). If cancelled for a key found in the keys folder it is not asked again (a key file set in
     * the preference is asked again on the next user action).
     * 
     * @param parent the parent window for the dialog
     * @param askUser if the user can be asked for the passphrases (only on user actions)
     */
    static void askSftpKeyPassphrasesIfNeeded(Window parent, boolean askUser) {
        if (!askUser)
            return;

        boolean keysFolder = GeneralPreferences.logsDownloaderSftpPrivateKey != null
                && GeneralPreferences.logsDownloaderSftpPrivateKey.isDirectory();
        synchronized (SFTP_KEY_PASSPHRASE_ASK_LOCK) {
            for (File key : getSftpKeyFiles()) {
                String path = key.getAbsolutePath();
                if (sftpKeyPassphrases.containsKey(path) || sftpKeyPassphrasesDeclined.contains(path))
                    continue;

                KeyPair keyPair = loadSftpKey(key);
                if (keyPair == null)
                    continue;
                try {
                    if (!keyPair.isEncrypted())
                        continue;

                    String label = I18n.text("Passphrase");
                    while (true) {
                        String passphrase = showSftpKeyPassphraseDialog(key, label, parent);
                        if (passphrase == null || passphrase.isEmpty()) { // Cancelled
                            if (keysFolder)
                                sftpKeyPassphrasesDeclined.add(path);
                            break;
                        }
                        if (keyPair.decrypt(passphrase)) {
                            sftpKeyPassphrases.put(path, passphrase);
                            break;
                        }
                        label = I18n.text("Wrong passphrase");
                    }
                }
                finally {
                    keyPair.dispose();
                }
            }
        }
    }

    /**
     * @return the SFTP private keys ({@link #getSftpKeyFiles()}) not encrypted or with the passphrase known, as
     *         key file to passphrase ({@code null} if not encrypted)
     */
    private static LinkedHashMap<File, String> getUsableSftpKeys() {
        LinkedHashMap<File, String> usable = new LinkedHashMap<>();
        for (File key : getSftpKeyFiles()) {
            String passphrase = sftpKeyPassphrases.get(key.getAbsolutePath());
            if (passphrase != null) {
                usable.put(key, passphrase);
                continue;
            }

            KeyPair keyPair = loadSftpKey(key);
            if (keyPair == null)
                continue;
            if (!keyPair.isEncrypted())
                usable.put(key, null);
            keyPair.dispose();
        }
        return usable;
    }

    /**
     * @return the private key or {@code null} if not loaded (only warned if it is the file set in the preference,
     *         the other files of a keys folder may not be keys)
     */
    private static KeyPair loadSftpKey(File privateKey) {
        try {
            return KeyPair.load(new JSch(), privateKey.getAbsolutePath());
        }
        catch (JSchException e) {
            String msg = "Error loading the SFTP private key '" + privateKey + "': " + e.getMessage();
            if (privateKey.equals(GeneralPreferences.logsDownloaderSftpPrivateKey))
                NeptusLog.pub().warn(msg);
            else
                NeptusLog.pub().debug(msg);
            return null;
        }
    }

    /**
     * Shows the private key passphrase dialog in the EDT.
     * 
     * @return the passphrase or {@code null} if cancelled
     */
    private static String showSftpKeyPassphraseDialog(File privateKey, String label, Window parent) {
        String[] result = new String[1];
        Runnable show = () -> result[0] = GuiUtils.askSecretCredentials(parent,
                I18n.textf("SFTP Private Key %file", privateKey.getAbsolutePath()), label, "");

        if (SwingUtilities.isEventDispatchThread()) {
            show.run();
        }
        else {
            try {
                SwingUtilities.invokeAndWait(show);
            }
            catch (Exception e) {
                NeptusLog.pub().warn("Error asking the SFTP private key passphrase: " + e.getMessage());
                return null;
            }
        }
        return result[0];
    }

    /**
     * @return the name of the system (systemName) server (serverKey) to show on the login
     */
    static String getCredentialsName(String systemName, String serverKey) {
        return LogsDownloaderWorker.SERVER_MAIN.equals(serverKey) ? systemName : systemName + "_" + serverKey;
    }

    /**
     * Shows the login dialog (host and port not editable) in the EDT.
     * 
     * @return {username, password} or {@code null} if cancelled
     */
    /**
     * Shows the login dialog with the host and port editable (in the EDT), until the port is a number.
     *
     * @return {host, username, password, port} or {@code null} if cancelled
     */
    private static String[] showTargetDialog(String title, String host, int port, String username, Window parent) {
        String[][] result = new String[1][];
        Runnable show = () -> {
            String h = host;
            String u = username == null ? "" : username;
            int p = port;
            while (true) {
                String[] ret = SSHConnectionDialog.showConnectionDialog(h, u, "", p, title, parent, true, true, true,
                        true);
                if (ret.length == 0)
                    return;
                h = ret[0].trim();
                u = ret[1].trim();
                try {
                    p = Integer.parseInt(ret[3].trim());
                    if (!h.isEmpty() && p > 0 && p < 65536) {
                        result[0] = new String[] { h, u, ret[2], "" + p };
                        return;
                    }
                }
                catch (NumberFormatException e) {
                    NeptusLog.pub().debug(e.getMessage());
                }
            }
        };
        if (!runInEdt(show, "Error asking the server for '" + title + "'"))
            return null;
        return result[0];
    }

    private static String[] showLoginDialog(String title, String host, int port, String username, Window parent) {
        String[][] result = new String[1][];
        Runnable show = () -> {
            String[] ret = SSHConnectionDialog.showConnectionDialog(host, username == null ? "" : username, "",
                    port, title, parent, false, false, true, true);
            result[0] = ret.length == 0 ? null : new String[] { ret[1], ret[2] };
        };
        if (!runInEdt(show, "Error asking credentials for '" + title + "'"))
            return null;
        return result[0];
    }

    /**
     * Runs in the EDT and waits for it.
     * 
     * @return {@code false} on error
     */
    /**
     * Tells the user that the login was not done and why (on the progress and in a dialog), before asking again.
     *
     * @param title the dialog title
     * @param client the client that tried the login
     * @param username the user tried
     * @param parent the parent window for the dialog
     * @param progress to show the refusal (can be {@code null})
     */
    private static void showLoginRefused(String title, FtpDownloader client, String username, Window parent,
            ConnectionProgress progress) {
        String target = (username == null || username.isEmpty() ? "" : username + "@") + client.getHost() + ":"
                + client.getPort();
        String reason = client.getLastLoginError() == null ? I18n.text("unknown reason")
                : client.getLastLoginError();
        StringBuilder msg = new StringBuilder();
        LoginFailure failure = client instanceof SftpDownloader ? ((SftpDownloader) client).getLastLoginFailure()
                : LoginFailure.AUTH;
        switch (failure) {
            case UNREACHABLE:
                msg.append(I18n.textf("%target did not answer (%reason).", target, reason));
                break;
            case NOT_SSH:
                msg.append(I18n.textf("%target is not an SSH server.", target));
                break;
            case NO_LOGS_DIR:
                msg.append(I18n.textf("Logged in as %target, but %reason.", target, reason));
                break;
            default:
                msg.append(I18n.textf("Login refused for %target (%reason).", target, reason));
                if (client instanceof SftpDownloader)
                    msg.append("\n").append(I18n.text(
                            "Wrong password, or the server does not let this user log in with password (e.g. root only by key)."));
                break;
        }
        note(progress, msg.toString().split("\n")[0]);
        runInEdt(() -> JOptionPane.showMessageDialog(parent, msg.toString(), title, JOptionPane.WARNING_MESSAGE),
                "Error showing the login refusal for '" + title + "'");
    }

    private static boolean runInEdt(Runnable run, String errorMessage) {
        if (SwingUtilities.isEventDispatchThread()) {
            run.run();
            return true;
        }
        try {
            SwingUtilities.invokeAndWait(run);
            return true;
        }
        catch (Exception e) {
            NeptusLog.pub().warn(errorMessage + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * Return the file for the file name in the dirBaseToStoreFiles for logs and the logLabel
     * of the log selected.
     * 
     * Does not create the parent folders (except the dirBaseToStoreFiles ones).
     * 
     * @param name
     * @param dirBaseToStoreFiles
     * @param logLabel
     * @return
     */
    static File getFileTarget(String name, String dirBaseToStoreFiles, String logLabel) {
        File outFile = new File(getDirTarget(dirBaseToStoreFiles, logLabel), name);
        // outFile.getParentFile().mkdirs(); Taking this out to not create empty folders
        return outFile;
    }

    /**
     * Return the folderfor the dirBaseToStoreFiles for logs and the logLabel
     * of the log selected.
     * 
     * Does not create the parent folders (except the dirBaseToStoreFiles ones).
     * 
     * @param dirBaseToStoreFiles
     * @param logLabel
     * @return
     */
    static File getDirTarget(String dirBaseToStoreFiles, String logLabel) {
        File dirToStore = new File(dirBaseToStoreFiles);
        dirToStore.mkdirs();
        File dirTarget = new File(dirToStore, logLabel);
        // dirTarget.mkdirs(); Taking this out to not create empty folders
        return dirTarget;
    }

    /**
     * Return the file size (or in case is a folder, its content size).
     * 
     * @param fx
     * @param worker
     * @return Negative values for errors (HTTP like returns).
     */
    static long getDiskSizeFromLocal(LogFileInfo fx, LogsDownloaderWorker worker) {
        File fileTarget = LogsDownloaderWorkerUtil.getFileTarget(fx.getName(), 
                worker.getDirBaseToStoreFiles(), worker.getLogLabel());
        if (fileTarget == null)
            return -1;
        else if (fileTarget.exists()) {
            if (fileTarget.isFile()) {
                return fileTarget.length();
            }
            else if (fileTarget.isDirectory()) {
                long allSize = 0;
                for (LogFileInfo dirFileInfo : fx.getDirectoryContents()) {
                    long dfSize = getDiskSizeFromLocal(dirFileInfo, worker);
                    if (dfSize >= 0)
                        allSize += dfSize;
                }
                return allSize;
            }
            else
                return -500;
        }
        else if (!fileTarget.exists()) {
            return -400;
        }
        return -500;
    }

    /**
     * Finds the LogFolderInfo for the lfx in the logFolderList.
     * 
     * @param lfx
     * @param logFolderList
     * @return
     */
    static LogFolderInfo findLogFolderInfoForFile(LogFileInfo lfx, LogFolderInfoList logFolderList) {
        for (Object comp : logFolderList.getSelectedValues()) {
            try {
                LogFolderInfo logFd = (LogFolderInfo) comp;
                if (logFd.getLogFiles().contains(lfx))
                    return logFd;
            }
            catch (Exception e) {
                e.printStackTrace();
            }
        }
        return null;
    }


    /**
     * To test the login dialog.
     */
    public static void main(String[] args) {
        String[] ret = showLoginDialog("SFTP Login lauv-xplore-1", "10.0.10.80", SftpDownloader.DEFAULT_SFTP_PORT,
                "lsts", null);
        NeptusLog.pub().info("Entered: " + (ret == null ? "cancelled" : ret[0] + " / " + ret[1]));
    }
}
