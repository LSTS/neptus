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
 * Version 1.1 only (the "Licence"), appearing in the file LICENCE.md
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
 * Author: João Cordeiro
 * Nov 26, 2026
 */
package pt.lsts.neptus.ftp;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Vector;

import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPFile;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpATTRS;
import com.jcraft.jsch.SftpException;
import com.jcraft.jsch.UIKeyboardInteractive;
import com.jcraft.jsch.UserInfo;

import pt.lsts.neptus.NeptusLog;

/**
 * {@link FtpDownloader} that uses SFTP (on the port given, by default {@value #DEFAULT_SFTP_PORT}) with private keys
 * or with a username and password.
 *
 * SFTP has no chroot like the FTP server, so the paths given (as for the FTP, with "/" as the logs folder) are
 * relative to the base folder. The files are listed as {@link FTPFile} so the logs downloader keeps working the same.
 *
 * The login is only considered done if the base folder can be listed (e.g. systems that accept the login but
 * do not have the logs there), so the callers can try other ways.
 *
 * @author João Cordeiro
 */
public class SftpDownloader extends FtpDownloader {
    /** The SSH port used if none is given */
    public static final int DEFAULT_SFTP_PORT = 22;
    private static final int CONNECT_TIMEOUT_MILLIS = 5000;

    /** Why the last {@link SftpDownloader#renewClient(String, String)} failed */
    public enum LoginFailure {
        /** No failure (logged in or not tried yet) */
        NONE,
        /** The host did not answer or refused the connection on the SSH port */
        UNREACHABLE,
        /** The SSH server answered but the login was refused (or other SSH error) */
        AUTH,
        /** Logged in but the logs folder does not exist or can not be listed */
        NO_LOGS_DIR,
        /** The host answered on the port but it is not an SSH server (e.g. FTP) */
        NOT_SSH
    }

    /** The logs folder as given ("" for the folder the login lands on) */
    private final String baseDir;
    /** The absolute logs folder, resolved on login */
    private String remoteBaseDir = null;
    private final String sftpUsername;
    private final String sftpPassword;
    /** Private key file to passphrase ({@code null} if not encrypted) */
    private final LinkedHashMap<File, String> privateKeys = new LinkedHashMap<>();

    private Session session = null;
    private ChannelSftp channel = null;
    /** The last stream from {@link #retrieveFileStream(String, long)}, closed on {@link #completePendingCommand()} */
    private InputStream pendingStream = null;
    private LoginFailure lastLoginFailure = LoginFailure.NONE;

    /**
     * @param host
     * @param port the SSH port ({@value #DEFAULT_SFTP_PORT} if not positive)
     * @param baseDir the folder to be seen as "/" (e.g. "/opt/lsts/dune/log/lauv-xtreme-2"), "/" or empty for
     *            the folder the login lands on (like the FTP server root)
     * @param username
     * @param password {@code null} to use only the private keys
     * @param privateKeys private key file to passphrase ({@code null} if not encrypted), {@code null} or empty
     *            to use only the password
     */
    public SftpDownloader(String host, int port, String baseDir, String username, String password,
            Map<File, String> privateKeys) throws Exception {
        super(host, port > 0 ? port : DEFAULT_SFTP_PORT, false);
        String dir = baseDir == null ? "" : baseDir;
        while (dir.endsWith("/"))
            dir = dir.substring(0, dir.length() - 1);
        this.baseDir = dir;
        this.sftpUsername = username;
        this.sftpPassword = password;
        if (privateKeys != null)
            this.privateKeys.putAll(privateKeys);
    }

    /**
     * @return a new (not connected) client for the host with the same port, login and base folder
     */
    @Override
    public SftpDownloader newLike(String host) throws Exception {
        return new SftpDownloader(host, getPort(), baseDir, sftpUsername, sftpPassword, privateKeys);
    }

    /**
     * @return the URI of the login with the logs folder, e.g.
     *         "sftp://lsts@10.0.10.210:22/opt/lsts/dune/log/lauv-xplore-3/" (no password)
     */
    @Override
    public String getLoginUri() {
        return "sftp://" + sftpUsername + "@" + getHost() + ":" + getPort() + baseDir + "/";
    }

    /**
     * @return the folder seen as "/" as given ("" for the folder the login lands on)
     */
    public String getBaseDir() {
        return baseDir;
    }

    /**
     * @return the SFTP login username
     */
    public String getSftpUsername() {
        return sftpUsername;
    }

    /**
     * @return why the last {@link #renewClient(String, String)} or {@link #checkIsSshServer()} failed
     *         ({@link LoginFailure#NONE} if it did not)
     */
    public synchronized LoginFailure getLastLoginFailure() {
        return lastLoginFailure;
    }

    /**
     * Checks, without logging in, if the server on the host and port is an SSH one (it sends first its "SSH-"
     * version line). If not, {@link #getLastLoginFailure()} is {@link LoginFailure#UNREACHABLE} or
     * {@link LoginFailure#NOT_SSH}.
     *
     * @return if it is an SSH server
     */
    public synchronized boolean checkIsSshServer() {
        lastLoginFailure = LoginFailure.NONE;
        lastLoginError = null;
        try (Socket socket = new Socket()) {
            try {
                socket.connect(new InetSocketAddress(getHost(), getPort()), CONNECT_TIMEOUT_MILLIS);
            }
            catch (IOException e) {
                lastLoginFailure = LoginFailure.UNREACHABLE;
                lastLoginError = e.getMessage();
                NeptusLog.pub().warn(SftpDownloader.class.getSimpleName() + " :: " + getHost() + ":" + getPort()
                        + " did not answer (" + e.getMessage() + ")");
                return false;
            }
            socket.setSoTimeout(CONNECT_TIMEOUT_MILLIS);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            for (int i = 0; i < 10; i++) {
                String line = reader.readLine();
                if (line == null)
                    break;
                if (line.startsWith("SSH-"))
                    return true;
            }
        }
        catch (IOException e) {
            NeptusLog.pub().debug(e);
        }
        lastLoginFailure = LoginFailure.NOT_SSH;
        lastLoginError = "not an SSH server";
        NeptusLog.pub().warn(SftpDownloader.class.getSimpleName() + " :: " + getHost() + ":" + getPort()
                + " is not an SSH server");
        return false;
    }

    /**
     * The username and password given are ignored, the ones from the constructor are used.
     *
     * @return {@code true} if logged in and the base folder can be listed (if not, the connection is closed)
     */
    @Override
    public synchronized boolean renewClient(String username, String password) {
        close();
        lastLoginFailure = LoginFailure.NONE;
        lastLoginError = null;

        NeptusLog.pub().warn(SftpDownloader.class.getSimpleName() + " :: " + "connecting to " + getHost() + ":"
                + getPort() + " as " + sftpUsername);
        long t1 = System.currentTimeMillis();
        try {
            JSch jsch = new JSch();
            for (File key : privateKeys.keySet()) {
                try {
                    jsch.addIdentity(key.getAbsolutePath(), privateKeys.get(key));
                }
                catch (JSchException e) {
                    NeptusLog.pub().warn(SftpDownloader.class.getSimpleName() + " :: ignoring private key '" + key
                            + "' (" + e.getMessage() + ")");
                }
            }
            session = jsch.getSession(sftpUsername, getHost(), getPort());
            session.setConfig("StrictHostKeyChecking", "no");
            if (sftpPassword != null) {
                session.setPassword(sftpPassword);
                session.setUserInfo(new PasswordUserInfo(sftpPassword));
            }
            session.connect(CONNECT_TIMEOUT_MILLIS);
            channel = (ChannelSftp) session.openChannel("sftp");
            channel.connect(CONNECT_TIMEOUT_MILLIS);
            remoteBaseDir = baseDir.isEmpty() ? channel.pwd() : baseDir;
        }
        catch (SftpException e) {
            NeptusLog.pub().warn(SftpDownloader.class.getSimpleName() + " :: logged in " + getHost() + ":"
                    + getPort() + " but could not get the login folder (" + e.getMessage() + ")");
            lastLoginFailure = LoginFailure.NO_LOGS_DIR;
            lastLoginError = "could not get the login folder (" + e.getMessage() + ")";
            close();
            return false;
        }
        catch (JSchException e) {
            NeptusLog.pub().warn(SftpDownloader.class.getSimpleName() + " :: login failed on " + getHost() + ":"
                    + getPort() + " for " + sftpUsername + " (" + e.getMessage() + ")");
            lastLoginFailure = isUnreachable(e) ? LoginFailure.UNREACHABLE : LoginFailure.AUTH;
            lastLoginError = e.getMessage();
            close();
            return false;
        }

        if (!isBaseDirListable()) {
            NeptusLog.pub().warn(SftpDownloader.class.getSimpleName() + " :: logged in " + getHost() + ":"
                    + getPort() + " but the logs folder '" + remoteBaseDir + "' does not exist or can not be listed");
            lastLoginFailure = LoginFailure.NO_LOGS_DIR;
            lastLoginError = "the logs folder '" + remoteBaseDir + "' does not exist or can not be listed";
            close();
            return false;
        }

        NeptusLog.pub().warn(SftpDownloader.class.getSimpleName() + " :: " + "connected to " + getHost() + ":"
                + getPort() + " as " + sftpUsername + " (" + remoteBaseDir + ") took "
                + (System.currentTimeMillis() - t1) + "ms");
        return true;
    }

    /**
     * @return if the error is from the connection to the host (timeout, refused, no route or unknown host) and not
     *         from the SSH login
     */
    private static boolean isUnreachable(JSchException e) {
        if (e.getMessage() != null && e.getMessage().startsWith("timeout: socket is not established"))
            return true;
        for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException || cause instanceof SocketTimeoutException
                    || cause instanceof NoRouteToHostException || cause instanceof UnknownHostException)
                return true;
        }
        return false;
    }

    /**
     * @return if the base folder exists and can be listed
     */
    private boolean isBaseDirListable() {
        try {
            SftpATTRS attrs = channel.stat(remoteBaseDir);
            if (!attrs.isDir())
                return false;
            channel.ls(remoteBaseDir);
            return true;
        }
        catch (SftpException e) {
            return false;
        }
    }

    /**
     * Ignored, the host and port are the ones given on the constructor (from the SFTP service announced by the
     * system and not from the FTP one).
     */
    @Override
    public void setHostAndPort(String host, int port) {
    }

    @Override
    public synchronized FTPFile[] listFiles(String path) throws IOException {
        checkConnected();
        Vector<ChannelSftp.LsEntry> entries;
        try {
            entries = channel.ls(remotePath(path));
        }
        catch (SftpException e) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE)
                return new FTPFile[0];
            if (e.id == ChannelSftp.SSH_FX_PERMISSION_DENIED) {
                throw new AccessDeniedException(path, null, "no permission to list as " + sftpUsername + " on "
                        + getHost());
            }
            throw new IOException("Error listing '" + path + "': " + e.getMessage(), e);
        }

        ArrayList<FTPFile> files = new ArrayList<>();
        for (ChannelSftp.LsEntry entry : entries) {
            if (".".equals(entry.getFilename()) || "..".equals(entry.getFilename()))
                continue;
            files.add(toFtpFile(entry));
        }
        return files.toArray(new FTPFile[files.size()]);
    }

    @Override
    public synchronized InputStream retrieveFileStream(String path, long restartOffset) throws IOException {
        checkConnected();
        closePendingStream();
        try {
            pendingStream = channel.get(remotePath(path), null, restartOffset);
            return pendingStream;
        }
        catch (SftpException e) {
            throw new IOException("Error retrieving '" + path + "': " + e.getMessage(), e);
        }
    }

    /**
     * Closes the last stream from {@link #retrieveFileStream(String, long)}.
     */
    @Override
    public synchronized boolean completePendingCommand() {
        closePendingStream();
        return true;
    }

    @Override
    public synchronized boolean deleteFile(String path) throws IOException {
        checkConnected();
        try {
            channel.rm(remotePath(path));
            return true;
        }
        catch (SftpException e) {
            NeptusLog.pub().warn(SftpDownloader.class.getSimpleName() + " :: error deleting '" + path + "': "
                    + e.getMessage());
            return false;
        }
    }

    @Override
    public synchronized boolean removeDirectory(String path) throws IOException {
        checkConnected();
        try {
            channel.rmdir(remotePath(path));
            return true;
        }
        catch (SftpException e) {
            NeptusLog.pub().warn(SftpDownloader.class.getSimpleName() + " :: error removing folder '" + path
                    + "': " + e.getMessage());
            return false;
        }
    }

    /**
     * @return {@code null}, there is no FTP client
     */
    @Override
    public FTPClient getClient() {
        return null;
    }

    @Override
    public synchronized boolean isConnected() {
        return session != null && session.isConnected() && channel != null && channel.isConnected();
    }

    /**
     * The SSH session already knows when the server closed the connection.
     */
    @Override
    public synchronized boolean isAlive() {
        return isConnected();
    }

    @Override
    public synchronized void close() {
        closePendingStream();
        if (channel != null)
            channel.disconnect();
        if (session != null)
            session.disconnect();
        channel = null;
        session = null;
    }

    private void checkConnected() throws IOException {
        if (!isConnected())
            throw new IOException("Not connected to " + getHost() + ":" + getPort());
    }

    private void closePendingStream() {
        if (pendingStream == null)
            return;
        try {
            pendingStream.close();
        }
        catch (IOException e) {
            NeptusLog.pub().debug(e);
        }
        pendingStream = null;
    }

    /**
     * @param path the path as for the FTP ("/" or relative to it)
     * @return the absolute path inside the {@link #remoteBaseDir}
     */
    private String remotePath(String path) {
        String relative = path;
        while (relative.startsWith("/"))
            relative = relative.substring(1);
        while (relative.endsWith("/"))
            relative = relative.substring(0, relative.length() - 1);
        return relative.isEmpty() ? remoteBaseDir : remoteBaseDir + "/" + relative;
    }

    /**
     * Gives the password to the password and keyboard-interactive logins (no other prompts), only once each: if
     * refused, the login fails at once instead of retrying the same password until the server disconnects ("Too
     * many authentication failures").
     */
    private static class PasswordUserInfo implements UserInfo, UIKeyboardInteractive {
        private final String password;
        private boolean keyboardInteractivePrompted = false;

        PasswordUserInfo(String password) {
            this.password = password;
        }

        @Override
        public String getPassword() {
            return password;
        }

        @Override
        public boolean promptPassword(String message) {
            return false; // Already given with Session.setPassword, asked again only after a refusal
        }

        @Override
        public String getPassphrase() {
            return null;
        }

        @Override
        public boolean promptPassphrase(String message) {
            return false;
        }

        @Override
        public boolean promptYesNo(String message) {
            return false;
        }

        @Override
        public void showMessage(String message) {
            NeptusLog.pub().info(SftpDownloader.class.getSimpleName() + " :: " + message);
        }

        @Override
        public String[] promptKeyboardInteractive(String destination, String name, String instruction,
                String[] prompt, boolean[] echo) {
            if (keyboardInteractivePrompted)
                return null; // Cancels this method
            keyboardInteractivePrompted = true;
            String[] answers = new String[prompt.length];
            for (int i = 0; i < prompt.length; i++)
                answers[i] = echo[i] ? "" : password;
            return answers;
        }
    }

    private static FTPFile toFtpFile(ChannelSftp.LsEntry entry) {
        SftpATTRS attrs = entry.getAttrs();
        FTPFile file = new FTPFile();
        file.setName(entry.getFilename());
        file.setType(attrs.isDir() ? FTPFile.DIRECTORY_TYPE : FTPFile.FILE_TYPE);
        file.setSize(attrs.getSize());
        Calendar timestamp = Calendar.getInstance();
        timestamp.setTimeInMillis(attrs.getMTime() * 1000L);
        file.setTimestamp(timestamp);
        return file;
    }
}
