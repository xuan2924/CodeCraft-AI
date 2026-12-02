package ai.codecraft.model;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.HandshakeCompletedListener;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * SSLSocketFactory that pins all TCP connections strictly to a pre-validated {@link InetAddress} while preserving
 * TLS SNI and HTTPS hostname verification against the original logical hostname.
 */
final class PinnedSslSocketFactory extends SSLSocketFactory {
    private final SSLSocketFactory delegate;
    private final String expectedHost;
    private final InetAddress pinnedAddress;

    PinnedSslSocketFactory(String expectedHost, InetAddress pinnedAddress) {
        this((SSLSocketFactory) SSLSocketFactory.getDefault(), expectedHost, pinnedAddress);
    }

    PinnedSslSocketFactory(SSLSocketFactory delegate, String expectedHost, InetAddress pinnedAddress) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
        this.expectedHost = Objects.requireNonNull(expectedHost, "expectedHost must not be null");
        this.pinnedAddress = Objects.requireNonNull(pinnedAddress, "pinnedAddress must not be null");
    }

    @Override
    public String[] getDefaultCipherSuites() {
        return delegate.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket() {
        return new PinnedSslSocket(delegate, expectedHost, pinnedAddress);
    }

    @Override
    public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
        SSLSocket ssl = (SSLSocket) delegate.createSocket(s, expectedHost, port, autoClose);
        configureTls(ssl, expectedHost);
        return ssl;
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return connectPinned(port, null, 0);
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        return connectPinned(port, localHost, localPort);
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return connectPinned(port, null, 0);
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        return connectPinned(port, localAddress, localPort);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof PinnedSslSocketFactory that)) {
            return false;
        }
        return expectedHost.equalsIgnoreCase(that.expectedHost)
            && pinnedAddress.equals(that.pinnedAddress)
            && delegate.equals(that.delegate);
    }

    @Override
    public int hashCode() {
        return Objects.hash(expectedHost.toLowerCase(java.util.Locale.ROOT), pinnedAddress, delegate);
    }

    private SSLSocket connectPinned(int port, InetAddress localAddr, int localPort) throws IOException {
        Socket raw = new Socket();
        boolean wrapped = false;
        try {
            if (localAddr != null) {
                raw.bind(new InetSocketAddress(localAddr, localPort));
            }
            raw.connect(new InetSocketAddress(pinnedAddress, port));
            SSLSocket ssl = (SSLSocket) delegate.createSocket(raw, expectedHost, port, true);
            configureTls(ssl, expectedHost);
            wrapped = true;
            return ssl;
        } finally {
            if (!wrapped) {
                try {
                    raw.close();
                } catch (IOException ignored) {
                    // suppress cleanup failure when connect fails
                }
            }
        }
    }

    static void configureTls(SSLSocket ssl, String expectedHost) {
        SSLParameters params = ssl.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        if (!isIpLiteral(expectedHost)) {
            params.setServerNames(List.of(new SNIHostName(expectedHost)));
        }
        ssl.setSSLParameters(params);
    }

    static boolean isIpLiteral(String host) {
        if (host == null || host.isEmpty()) {
            return true;
        }
        if (host.indexOf(':') >= 0) {
            return true;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c != '.' && (c < '0' || c > '9')) {
                return false;
            }
        }
        return true;
    }

    /** Lazy-connect SSLSocket that forces TCP connect strictly to the pinned InetAddress. */
    private static final class PinnedSslSocket extends SSLSocket {
        private final SSLSocketFactory factory;
        private final String expectedHost;
        private final InetAddress pinnedAddress;
        private final List<HandshakeCompletedListener> listeners = new ArrayList<>();

        private volatile SSLSocket delegate;
        private volatile boolean closed;
        private Integer soTimeout;
        private Boolean tcpNoDelay;
        private Boolean keepAlive;
        private String[] enabledCipherSuites;
        private String[] enabledProtocols;
        private Boolean useClientMode;
        private Boolean needClientAuth;
        private Boolean wantClientAuth;
        private Boolean enableSessionCreation;
        private SSLParameters sslParameters;

        PinnedSslSocket(SSLSocketFactory factory, String expectedHost, InetAddress pinnedAddress) {
            this.factory = factory;
            this.expectedHost = expectedHost;
            this.pinnedAddress = pinnedAddress;
        }

        @Override
        public void connect(SocketAddress endpoint) throws IOException {
            connect(endpoint, 0);
        }

        @Override
        public synchronized void connect(SocketAddress endpoint, int timeout) throws IOException {
            if (closed) {
                throw new SocketException("Socket is closed");
            }
            int port = (endpoint instanceof InetSocketAddress isa && isa.getPort() > 0) ? isa.getPort() : 443;
            Socket raw = new Socket();
            boolean wrapped = false;
            try {
                if (soTimeout != null) {
                    raw.setSoTimeout(soTimeout);
                }
                if (tcpNoDelay != null) {
                    raw.setTcpNoDelay(tcpNoDelay);
                }
                if (keepAlive != null) {
                    raw.setKeepAlive(keepAlive);
                }
                raw.connect(new InetSocketAddress(pinnedAddress, port), timeout);
                SSLSocket ssl = (SSLSocket) factory.createSocket(raw, expectedHost, port, true);
                applyPreConnectOptions(ssl);
                configureTls(ssl, expectedHost);
                this.delegate = ssl;
                wrapped = true;
            } finally {
                if (!wrapped) {
                    try {
                        raw.close();
                    } catch (IOException ignored) {
                        // suppress cleanup failure when connect fails
                    }
                }
            }
        }

        private void applyPreConnectOptions(SSLSocket ssl) {
            if (sslParameters != null) {
                ssl.setSSLParameters(sslParameters);
            }
            if (enabledCipherSuites != null) {
                ssl.setEnabledCipherSuites(enabledCipherSuites);
            }
            if (enabledProtocols != null) {
                ssl.setEnabledProtocols(enabledProtocols);
            }
            if (useClientMode != null) {
                ssl.setUseClientMode(useClientMode);
            }
            if (needClientAuth != null) {
                ssl.setNeedClientAuth(needClientAuth);
            }
            if (wantClientAuth != null) {
                ssl.setWantClientAuth(wantClientAuth);
            }
            if (enableSessionCreation != null) {
                ssl.setEnableSessionCreation(enableSessionCreation);
            }
            for (HandshakeCompletedListener listener : listeners) {
                ssl.addHandshakeCompletedListener(listener);
            }
        }

        private SSLSocket requireConnected() throws IOException {
            SSLSocket s = delegate;
            if (s == null) {
                throw new SocketException("Socket is not connected");
            }
            return s;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            return requireConnected().getInputStream();
        }

        @Override
        public OutputStream getOutputStream() throws IOException {
            return requireConnected().getOutputStream();
        }

        @Override
        public synchronized void close() throws IOException {
            closed = true;
            SSLSocket s = delegate;
            if (s != null) {
                s.close();
            }
        }

        @Override
        public boolean isClosed() {
            SSLSocket s = delegate;
            return closed || (s != null && s.isClosed());
        }

        @Override
        public boolean isConnected() {
            SSLSocket s = delegate;
            return s != null && s.isConnected();
        }

        @Override
        public InetAddress getInetAddress() {
            SSLSocket s = delegate;
            return s != null ? s.getInetAddress() : pinnedAddress;
        }

        @Override
        public int getPort() {
            SSLSocket s = delegate;
            return s != null ? s.getPort() : 0;
        }

        @Override
        public InetAddress getLocalAddress() {
            SSLSocket s = delegate;
            return s != null ? s.getLocalAddress() : super.getLocalAddress();
        }

        @Override
        public int getLocalPort() {
            SSLSocket s = delegate;
            return s != null ? s.getLocalPort() : -1;
        }

        @Override
        public synchronized void setSoTimeout(int timeout) throws SocketException {
            this.soTimeout = timeout;
            SSLSocket s = delegate;
            if (s != null) {
                s.setSoTimeout(timeout);
            }
        }

        @Override
        public synchronized int getSoTimeout() throws SocketException {
            SSLSocket s = delegate;
            return s != null ? s.getSoTimeout() : (soTimeout != null ? soTimeout : 0);
        }

        @Override
        public synchronized void setTcpNoDelay(boolean on) throws SocketException {
            this.tcpNoDelay = on;
            SSLSocket s = delegate;
            if (s != null) {
                s.setTcpNoDelay(on);
            }
        }

        @Override
        public synchronized boolean getTcpNoDelay() throws SocketException {
            SSLSocket s = delegate;
            return s != null ? s.getTcpNoDelay() : Boolean.TRUE.equals(tcpNoDelay);
        }

        @Override
        public synchronized void setKeepAlive(boolean on) throws SocketException {
            this.keepAlive = on;
            SSLSocket s = delegate;
            if (s != null) {
                s.setKeepAlive(on);
            }
        }

        @Override
        public synchronized boolean getKeepAlive() throws SocketException {
            SSLSocket s = delegate;
            return s != null ? s.getKeepAlive() : Boolean.TRUE.equals(keepAlive);
        }

        @Override
        public String[] getSupportedCipherSuites() {
            SSLSocket s = delegate;
            return s != null ? s.getSupportedCipherSuites() : factory.getSupportedCipherSuites();
        }

        @Override
        public String[] getEnabledCipherSuites() {
            SSLSocket s = delegate;
            if (s != null) {
                return s.getEnabledCipherSuites();
            }
            return enabledCipherSuites != null ? enabledCipherSuites.clone() : factory.getDefaultCipherSuites();
        }

        @Override
        public synchronized void setEnabledCipherSuites(String[] suites) {
            this.enabledCipherSuites = suites == null ? null : suites.clone();
            SSLSocket s = delegate;
            if (s != null) {
                s.setEnabledCipherSuites(suites);
            }
        }

        @Override
        public String[] getSupportedProtocols() {
            SSLSocket s = delegate;
            return s != null ? s.getSupportedProtocols() : new String[]{"TLSv1.3", "TLSv1.2"};
        }

        @Override
        public String[] getEnabledProtocols() {
            SSLSocket s = delegate;
            if (s != null) {
                return s.getEnabledProtocols();
            }
            return enabledProtocols != null ? enabledProtocols.clone() : new String[]{"TLSv1.3", "TLSv1.2"};
        }

        @Override
        public synchronized void setEnabledProtocols(String[] protocols) {
            this.enabledProtocols = protocols == null ? null : protocols.clone();
            SSLSocket s = delegate;
            if (s != null) {
                s.setEnabledProtocols(protocols);
            }
        }

        @Override
        public SSLSession getSession() {
            SSLSocket s = delegate;
            if (s == null) {
                throw new IllegalStateException("Socket is not connected");
            }
            return s.getSession();
        }

        @Override
        public SSLSession getHandshakeSession() {
            SSLSocket s = delegate;
            return s != null ? s.getHandshakeSession() : null;
        }

        @Override
        public synchronized void addHandshakeCompletedListener(HandshakeCompletedListener listener) {
            listeners.add(listener);
            SSLSocket s = delegate;
            if (s != null) {
                s.addHandshakeCompletedListener(listener);
            }
        }

        @Override
        public synchronized void removeHandshakeCompletedListener(HandshakeCompletedListener listener) {
            listeners.remove(listener);
            SSLSocket s = delegate;
            if (s != null) {
                s.removeHandshakeCompletedListener(listener);
            }
        }

        @Override
        public void startHandshake() throws IOException {
            requireConnected().startHandshake();
        }

        @Override
        public synchronized void setUseClientMode(boolean mode) {
            this.useClientMode = mode;
            SSLSocket s = delegate;
            if (s != null) {
                s.setUseClientMode(mode);
            }
        }

        @Override
        public synchronized boolean getUseClientMode() {
            SSLSocket s = delegate;
            return s != null ? s.getUseClientMode() : (useClientMode == null || useClientMode);
        }

        @Override
        public synchronized void setNeedClientAuth(boolean need) {
            this.needClientAuth = need;
            SSLSocket s = delegate;
            if (s != null) {
                s.setNeedClientAuth(need);
            }
        }

        @Override
        public synchronized boolean getNeedClientAuth() {
            SSLSocket s = delegate;
            return s != null ? s.getNeedClientAuth() : Boolean.TRUE.equals(needClientAuth);
        }

        @Override
        public synchronized void setWantClientAuth(boolean want) {
            this.wantClientAuth = want;
            SSLSocket s = delegate;
            if (s != null) {
                s.setWantClientAuth(want);
            }
        }

        @Override
        public synchronized boolean getWantClientAuth() {
            SSLSocket s = delegate;
            return s != null ? s.getWantClientAuth() : Boolean.TRUE.equals(wantClientAuth);
        }

        @Override
        public synchronized void setEnableSessionCreation(boolean flag) {
            this.enableSessionCreation = flag;
            SSLSocket s = delegate;
            if (s != null) {
                s.setEnableSessionCreation(flag);
            }
        }

        @Override
        public synchronized boolean getEnableSessionCreation() {
            SSLSocket s = delegate;
            return s != null ? s.getEnableSessionCreation() : (enableSessionCreation == null || enableSessionCreation);
        }

        @Override
        public synchronized SSLParameters getSSLParameters() {
            SSLSocket s = delegate;
            if (s != null) {
                return s.getSSLParameters();
            }
            return sslParameters != null ? sslParameters : new SSLParameters();
        }

        @Override
        public synchronized void setSSLParameters(SSLParameters params) {
            this.sslParameters = params;
            SSLSocket s = delegate;
            if (s != null) {
                s.setSSLParameters(params);
            }
        }

        @Override
        public String getApplicationProtocol() {
            SSLSocket s = delegate;
            return s != null ? s.getApplicationProtocol() : "";
        }

        @Override
        public String getHandshakeApplicationProtocol() {
            SSLSocket s = delegate;
            return s != null ? s.getHandshakeApplicationProtocol() : null;
        }
    }
}
