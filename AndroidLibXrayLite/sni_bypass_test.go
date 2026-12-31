package libv2ray

import (
	"bytes"
	"context"
	"io"
	"net"
	"testing"
	"time"

	corenet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/transport/internet"
)

type recordingConn struct {
	writes [][]byte
	buffer bytes.Buffer
	closed bool
}

func (c *recordingConn) Read(p []byte) (int, error) { return 0, io.EOF }
func (c *recordingConn) Write(p []byte) (int, error) {
	c.writes = append(c.writes, append([]byte(nil), p...))
	return c.buffer.Write(p)
}
func (c *recordingConn) Close() error { c.closed = true; return nil }
func (c *recordingConn) LocalAddr() net.Addr { return &net.TCPAddr{} }
func (c *recordingConn) RemoteAddr() net.Addr { return &net.TCPAddr{} }
func (c *recordingConn) SetDeadline(time.Time) error { return nil }
func (c *recordingConn) SetReadDeadline(time.Time) error { return nil }
func (c *recordingConn) SetWriteDeadline(time.Time) error { return nil }

type recordingSystemDialer struct {
	conn corenet.Conn
}

func (d *recordingSystemDialer) Dial(context.Context, corenet.Address, corenet.Destination, *internet.SocketConfig) (corenet.Conn, error) {
	return d.conn, nil
}

func (d *recordingSystemDialer) DestIpAddress() corenet.IP { return nil }

func TestSniBypassSplitsClientHelloIntoSmallWritesWithoutChangingBytes(t *testing.T) {
	hello := testClientHello("example.com")
	cut, state := locateClientHelloSni(hello)
	if state != clientHelloFound {
		t.Fatal("test ClientHello did not contain a valid SNI")
	}

	sniStart := bytes.Index(hello, []byte("example.com"))
	expectedCut := sniStart + len("example.com") + 4
	if expectedCut > len(hello) {
		expectedCut = len(hello)
	}
	if sniStart < 0 || cut != expectedCut {
		t.Fatalf("shard cutoff = %d, want SNI end plus four bytes", cut)
	}

	segments := planSniShardSegments(hello, cut)
	if len(segments) < 3 {
		t.Fatalf("expected several small segments, got %d", len(segments))
	}
	var prefixBytes int
	var plannedDelay time.Duration
	for index, segment := range segments {
		plannedDelay += segment.delay
		if prefixBytes < cut {
			if len(segment.data) == 0 || len(segment.data) > 8 {
				t.Fatalf("prefix segment %d has invalid size %d", index, len(segment.data))
			}
			if prefixBytes+len(segment.data) < cut && len(segment.data) < 3 {
				t.Fatalf("non-final prefix segment %d is smaller than 3 bytes", index)
			}
			prefixBytes += len(segment.data)
		} else if !bytes.Equal(segment.data, hello[cut:]) {
			t.Fatal("bytes after the SNI padding were not kept as one unchanged tail")
		}
	}
	if prefixBytes != cut {
		t.Fatalf("sharded prefix length = %d, want %d", prefixBytes, cut)
	}
	if plannedDelay > 100*time.Millisecond {
		t.Fatalf("planned pacing delay %s exceeds 100 ms", plannedDelay)
	}

	underlying := &recordingConn{}
	if err := writeClientHelloShards(underlying, hello, cut); err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(underlying.buffer.Bytes(), hello) {
		t.Fatal("sharded ClientHello bytes differ from the original")
	}
	if len(underlying.writes) < 3 {
		t.Fatalf("expected multiple small writes, got %d", len(underlying.writes))
	}
	var writtenPrefix int
	for index, write := range underlying.writes {
		if writtenPrefix < cut {
			if len(write) == 0 || len(write) > 8 {
				t.Fatalf("actual prefix write %d has invalid size %d", index, len(write))
			}
			writtenPrefix += len(write)
		}
	}
	if writtenPrefix != cut {
		t.Fatalf("actual sharded prefix length = %d, want %d", writtenPrefix, cut)
	}
}

func TestSniBypassBuffersIncompleteClientHello(t *testing.T) {
	hello := testClientHello("example.com")
	underlying := &recordingConn{}
	conn := &sniBypassConn{Conn: underlying}

	first := hello[:3]
	written, err := conn.Write(first)
	if err != nil || written != len(first) {
		t.Fatalf("first Write = (%d, %v)", written, err)
	}
	if underlying.buffer.Len() != 0 {
		t.Fatal("incomplete TLS header was sent before it could be inspected")
	}

	written, err = conn.Write(hello[3:])
	if err != nil || written != len(hello)-3 {
		t.Fatalf("second Write = (%d, %v)", written, err)
	}
	if !bytes.Equal(underlying.buffer.Bytes(), hello) {
		t.Fatal("buffered ClientHello bytes differ from original")
	}
	if len(underlying.writes) < 3 {
		t.Fatalf("expected small sharded writes, got %d", len(underlying.writes))
	}
}

func TestSniBypassHandlesClientHelloSplitAcrossTlsRecords(t *testing.T) {
	hello := testClientHello("example.com")
	handshake := hello[5:]
	split := bytes.Index(hello, []byte("example.com")) - 5 + len("example.com")/2
	records := append(testTLSRecord(handshake[:split]), testTLSRecord(handshake[split:])...)
	underlying := &recordingConn{}
	conn := &sniBypassConn{Conn: underlying}

	written, err := conn.Write(records)
	if err != nil || written != len(records) {
		t.Fatalf("Write = (%d, %v)", written, err)
	}
	if !bytes.Equal(underlying.buffer.Bytes(), records) {
		t.Fatal("multi-record ClientHello bytes differ from original")
	}
	if len(underlying.writes) < 3 {
		t.Fatalf("expected small sharded writes, got %d", len(underlying.writes))
	}
}

func TestSniBypassShardsFourHandshakeBytesAfterSniAcrossRecordBoundary(t *testing.T) {
	hello := testClientHello("example.com")
	handshake := hello[5:]
	_, sniEnd, state := clientHelloSniRange(handshake)
	if state != clientHelloFound {
		t.Fatal("test ClientHello did not contain a valid SNI")
	}

	firstRecord := testTLSRecord(handshake[:sniEnd])
	secondRecord := testTLSRecord(handshake[sniEnd:])
	records := append(firstRecord, secondRecord...)
	cut, state := locateClientHelloSni(records)
	if state != clientHelloFound {
		t.Fatal("multi-record ClientHello was not recognized")
	}

	expectedCut := len(firstRecord) + 5 + 4
	if cut != expectedCut {
		t.Fatalf("shard cutoff = %d, want %d (four handshake bytes after the next TLS record header)", cut, expectedCut)
	}

	underlying := &recordingConn{}
	if err := writeClientHelloShards(underlying, records, cut); err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(underlying.buffer.Bytes(), records) {
		t.Fatal("multi-record ClientHello bytes differ from original")
	}
	if len(underlying.writes) < 3 {
		t.Fatalf("expected several small writes, got %d", len(underlying.writes))
	}
}

func TestSniBypassBuffersClientHelloAcrossTlsRecordWrites(t *testing.T) {
	hello := testClientHello("example.com")
	handshake := hello[5:]
	split := bytes.Index(hello, []byte("example.com")) - 5 + len("example.com")/2
	firstRecord := testTLSRecord(handshake[:split])
	secondRecord := testTLSRecord(handshake[split:])
	underlying := &recordingConn{}
	conn := &sniBypassConn{Conn: underlying}

	if written, err := conn.Write(firstRecord); err != nil || written != len(firstRecord) {
		t.Fatalf("first Write = (%d, %v)", written, err)
	}
	if underlying.buffer.Len() != 0 {
		t.Fatal("incomplete multi-record ClientHello was sent before inspection completed")
	}

	if written, err := conn.Write(secondRecord); err != nil || written != len(secondRecord) {
		t.Fatalf("second Write = (%d, %v)", written, err)
	}
	if !bytes.Equal(underlying.buffer.Bytes(), append(firstRecord, secondRecord...)) {
		t.Fatal("buffered multi-record ClientHello bytes differ from original")
	}
	if len(underlying.writes) < 3 {
		t.Fatalf("expected small sharded writes, got %d", len(underlying.writes))
	}
}

func TestSniBypassPassesShortNonTlsWritesImmediately(t *testing.T) {
	payload := []byte("GET")
	underlying := &recordingConn{}
	conn := &sniBypassConn{Conn: underlying}

	written, err := conn.Write(payload)
	if err != nil || written != len(payload) {
		t.Fatalf("Write = (%d, %v)", written, err)
	}
	if !bytes.Equal(underlying.buffer.Bytes(), payload) {
		t.Fatal("short non-TLS data was buffered instead of being passed through immediately")
	}
}

func TestSniBypassPassesNonTlsDataUnchanged(t *testing.T) {
	payload := []byte("plain tcp payload")
	underlying := &recordingConn{}
	conn := &sniBypassConn{Conn: underlying}

	written, err := conn.Write(payload)
	if err != nil || written != len(payload) {
		t.Fatalf("Write = (%d, %v)", written, err)
	}
	if !bytes.Equal(underlying.buffer.Bytes(), payload) {
		t.Fatal("non-TLS payload changed")
	}
	if len(underlying.writes) != 1 {
		t.Fatalf("expected one unmodified write, got %d", len(underlying.writes))
	}
}

func TestSniBypassPassesClientHelloWithoutSniUnchanged(t *testing.T) {
	hello := testClientHello("")
	underlying := &recordingConn{}
	conn := &sniBypassConn{Conn: underlying}

	written, err := conn.Write(hello)
	if err != nil || written != len(hello) {
		t.Fatalf("Write = (%d, %v)", written, err)
	}
	if !bytes.Equal(underlying.buffer.Bytes(), hello) {
		t.Fatal("ClientHello without SNI changed")
	}
	if len(underlying.writes) != 1 {
		t.Fatalf("expected one unmodified write, got %d", len(underlying.writes))
	}
}

func TestSniBypassPassesIpAddressSniUnchanged(t *testing.T) {
	hello := testClientHello("192.0.2.1")
	underlying := &recordingConn{}
	conn := &sniBypassConn{Conn: underlying}

	written, err := conn.Write(hello)
	if err != nil || written != len(hello) {
		t.Fatalf("Write = (%d, %v)", written, err)
	}
	if !bytes.Equal(underlying.buffer.Bytes(), hello) {
		t.Fatal("ClientHello with IP-address SNI must pass through unchanged")
	}
	if len(underlying.writes) != 1 {
		t.Fatalf("expected one unmodified IP-SNI write, got %d", len(underlying.writes))
	}
}

func TestSniBypassPassesMalformedSniUnchanged(t *testing.T) {
	hello := testClientHello("-invalid.example")
	underlying := &recordingConn{}
	conn := &sniBypassConn{Conn: underlying}

	written, err := conn.Write(hello)
	if err != nil || written != len(hello) {
		t.Fatalf("Write = (%d, %v)", written, err)
	}
	if !bytes.Equal(underlying.buffer.Bytes(), hello) {
		t.Fatal("ClientHello with invalid SNI must pass through unchanged")
	}
	if len(underlying.writes) != 1 {
		t.Fatalf("expected one unmodified invalid-SNI write, got %d", len(underlying.writes))
	}
}

func TestSniBypassPassesClientHelloWithEchUnchanged(t *testing.T) {
	hello := testClientHelloWithEch("example.com")
	underlying := &recordingConn{}
	conn := &sniBypassConn{Conn: underlying}

	written, err := conn.Write(hello)
	if err != nil || written != len(hello) {
		t.Fatalf("Write = (%d, %v)", written, err)
	}
	if !bytes.Equal(underlying.buffer.Bytes(), hello) {
		t.Fatal("ECH ClientHello must pass through unchanged")
	}
	if len(underlying.writes) != 1 {
		t.Fatalf("expected one unmodified ECH write, got %d", len(underlying.writes))
	}
}

func TestSniBypassFlushesPendingBytesOnClose(t *testing.T) {
	underlying := &recordingConn{}
	conn := &sniBypassConn{Conn: underlying}
	payload := []byte{22, 3, 1}

	if _, err := conn.Write(payload); err != nil {
		t.Fatal(err)
	}
	if err := conn.Close(); err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(underlying.buffer.Bytes(), payload) {
		t.Fatal("pending bytes were lost on close")
	}
	if !underlying.closed {
		t.Fatal("underlying connection was not closed")
	}
}

func TestSniBypassDisabledDoesNotWrap(t *testing.T) {
	activeSniBypass.Store(&sniBypassConfiguration{
		enabled: false,
		tags:    map[string]struct{}{"proxy-proxy-1-node": {}},
	})
	defer activeSniBypass.Store(nil)

	destination := corenet.TCPDestination(corenet.DomainAddress("example.com"), corenet.Port(443))
	ctx := session.ContextWithOutbounds(context.Background(), []*session.Outbound{{Tag: "proxy-proxy-1-node"}})
	dialer := &sniBypassSystemDialer{base: &recordingSystemDialer{conn: &recordingConn{}}}
	conn, err := dialer.Dial(ctx, nil, destination, nil)
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := conn.(*sniBypassConn); ok {
		t.Fatal("disabled SNI Bypass wrapped a connection")
	}
}

func TestSniBypassWrapsOnlyConfiguredTcpOutbound(t *testing.T) {
	activeSniBypass.Store(&sniBypassConfiguration{
		enabled: true,
		tags:    map[string]struct{}{"proxy-proxy-1-node": {}},
	})
	defer activeSniBypass.Store(nil)

	destination := corenet.TCPDestination(corenet.DomainAddress("example.com"), corenet.Port(443))
	base := &recordingSystemDialer{conn: &recordingConn{}}
	dialer := &sniBypassSystemDialer{base: base}

	unrelated := session.ContextWithOutbounds(context.Background(), []*session.Outbound{{Tag: "proxy-routing-1"}})
	conn, err := dialer.Dial(unrelated, nil, destination, nil)
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := conn.(*sniBypassConn); ok {
		t.Fatal("unrelated routing outbound was wrapped")
	}

	primary := session.ContextWithOutbounds(context.Background(), []*session.Outbound{{Tag: "proxy-proxy-1-node"}})
	conn, err = dialer.Dial(primary, nil, destination, nil)
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := conn.(*sniBypassConn); !ok {
		t.Fatal("configured primary outbound was not wrapped")
	}

	udp := corenet.UDPDestination(corenet.DomainAddress("example.com"), corenet.Port(443))
	conn, err = dialer.Dial(primary, nil, udp, nil)
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := conn.(*sniBypassConn); ok {
		t.Fatal("UDP connection was wrapped")
	}
}

func testClientHello(serverName string) []byte {
	var extensions []byte
	if serverName != "" {
		name := []byte(serverName)
		listLength := len(name) + 3
		extensionLength := listLength + 2
		extensions = []byte{
			0, 0,
			byte(extensionLength >> 8), byte(extensionLength),
			byte(listLength >> 8), byte(listLength),
			0, byte(len(name) >> 8), byte(len(name)),
		}
		extensions = append(extensions, name...)
		extensions = append(extensions, 0, 43, 0, 2, 3, 4)
	}

	body := append([]byte{3, 3}, make([]byte, 32)...)
	body = append(body, 0, 0, 2, 0x13, 1, 1, 0)
	if len(extensions) > 0 {
		body = append(body, byte(len(extensions)>>8), byte(len(extensions)))
		body = append(body, extensions...)
	}
	handshake := []byte{
		1,
		byte(len(body) >> 16),
		byte(len(body) >> 8),
		byte(len(body)),
	}
	handshake = append(handshake, body...)
	return testTLSRecord(handshake)
}

func testClientHelloWithEch(serverName string) []byte {
	hello := testClientHello(serverName)
	handshake := append([]byte(nil), hello[5:]...)
	extensionLengthOffset := 4 + 41
	extensionLength := int(handshake[extensionLengthOffset])<<8 | int(handshake[extensionLengthOffset+1])
	echExtension := []byte{0xfe, 0x0d, 0, 1, 0}
	insertAt := extensionLengthOffset + 2 + extensionLength
	updated := append([]byte(nil), handshake[:insertAt]...)
	updated = append(updated, echExtension...)
	newExtensionsLength := extensionLength + len(echExtension)
	updated[extensionLengthOffset] = byte(newExtensionsLength >> 8)
	updated[extensionLengthOffset+1] = byte(newExtensionsLength)
	newHandshakeLength := len(updated) - 4
	updated[1] = byte(newHandshakeLength >> 16)
	updated[2] = byte(newHandshakeLength >> 8)
	updated[3] = byte(newHandshakeLength)
	return testTLSRecord(updated)
}

func testTLSRecord(payload []byte) []byte {
	record := []byte{22, 3, 1, byte(len(payload) >> 8), byte(len(payload))}
	return append(record, payload...)
}


func TestSniBypassSystemDialerUsesXrayOutboundTag(t *testing.T) {
	controller := &CoreController{}
	underlying := &recordingConn{}
	base := &recordingSystemDialer{conn: underlying}
	dialer := &sniBypassSystemDialer{base: base}

	controller.ConfigureSniBypass(true, `["sni-eligible"]`)
	defer controller.ConfigureSniBypass(false, "[]")

	ctx := session.ContextWithOutbounds(context.Background(), []*session.Outbound{
		{Tag: "sni-eligible"},
	})
	destination := corenet.TCPDestination(corenet.DomainAddress("example.com"), 443)

	conn, err := dialer.Dial(ctx, corenet.IPAddress(net.IPv4zero), destination, nil)
	if err != nil {
		t.Fatalf("SystemDialer.Dial() error = %v", err)
	}
	if _, ok := conn.(*sniBypassConn); !ok {
		t.Fatalf("eligible Xray outbound returned %T, want *sniBypassConn", conn)
	}

	hello := testClientHello("example.com")
	written, err := conn.Write(hello)
	if err != nil || written != len(hello) {
		t.Fatalf("Write() = (%d, %v), want (%d, nil)", written, err, len(hello))
	}
	if !bytes.Equal(underlying.buffer.Bytes(), hello) {
		t.Fatal("SystemDialer SNI path changed ClientHello bytes")
	}
	if len(underlying.writes) < 3 {
		t.Fatalf("eligible Xray outbound did not shard ClientHello: got %d writes", len(underlying.writes))
	}
}

func TestSniBypassSystemDialerLeavesIneligibleOutboundAndUdpUnchanged(t *testing.T) {
	controller := &CoreController{}
	controller.ConfigureSniBypass(true, `["sni-eligible"]`)
	defer controller.ConfigureSniBypass(false, "[]")

	tests := []struct {
		name        string
		tag         string
		network     corenet.Network
	}{
		{name: "ineligible outbound", tag: "ordinary-proxy", network: corenet.Network_TCP},
		{name: "UDP outbound", tag: "sni-eligible", network: corenet.Network_UDP},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			underlying := &recordingConn{}
			dialer := &sniBypassSystemDialer{base: &recordingSystemDialer{conn: underlying}}
			ctx := session.ContextWithOutbounds(context.Background(), []*session.Outbound{
				{Tag: test.tag},
			})
			destination := corenet.Destination{
				Network: test.network,
				Address: corenet.DomainAddress("example.com"),
				Port:    443,
			}

			conn, err := dialer.Dial(ctx, corenet.IPAddress(net.IPv4zero), destination, nil)
			if err != nil {
				t.Fatalf("SystemDialer.Dial() error = %v", err)
			}
			if conn != underlying {
				t.Fatalf("ineligible path returned %T, want original connection", conn)
			}

			payload := testClientHello("example.com")
			if _, err := conn.Write(payload); err != nil {
				t.Fatalf("Write() error = %v", err)
			}
			if len(underlying.writes) != 1 || !bytes.Equal(underlying.writes[0], payload) {
				t.Fatalf("non-SNI path did not pass payload through unchanged: writes=%d", len(underlying.writes))
			}
		})
	}
}


func TestXrayDialSystemUsesSniBypassForEligibleOutboundOnLocalTcpListener(t *testing.T) {
	controller := &CoreController{}
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("net.Listen() error = %v", err)
	}
	defer listener.Close()

	type acceptResult struct {
		payload []byte
		err     error
	}
	accepted := make(chan acceptResult, 1)
	go func() {
		serverConn, acceptErr := listener.Accept()
		if acceptErr != nil {
			accepted <- acceptResult{err: acceptErr}
			return
		}
		defer serverConn.Close()
		payload, readErr := io.ReadAll(serverConn)
		accepted <- acceptResult{payload: payload, err: readErr}
	}()

	controller.ConfigureSniBypass(true, `["sni-eligible"]`)
	defer controller.ConfigureSniBypass(false, "[]")

	addr := listener.Addr().(*net.TCPAddr)
	destination := corenet.TCPDestination(corenet.IPAddress(addr.IP), corenet.Port(addr.Port))
	ctx := session.ContextWithOutbounds(context.Background(), []*session.Outbound{
		{Tag: "sni-eligible"},
	})

	// Exercise Xray's public system-dial entry point. Package init installs
	// sniBypassSystemDialer through internet.UseAlternativeSystemDialer.
	clientConn, err := internet.DialSystem(ctx, destination, nil)
	if err != nil {
		t.Fatalf("internet.DialSystem() error = %v", err)
	}

	hello := testClientHello("example.com")
	if written, writeErr := clientConn.Write(hello); writeErr != nil || written != len(hello) {
		_ = clientConn.Close()
		t.Fatalf("DialSystem connection Write() = (%d, %v), want (%d, nil)", written, writeErr, len(hello))
	}
	if err := clientConn.Close(); err != nil {
		t.Fatalf("DialSystem connection Close() error = %v", err)
	}

	select {
	case result := <-accepted:
		if result.err != nil {
			t.Fatalf("local TCP listener read error = %v", result.err)
		}
		if !bytes.Equal(result.payload, hello) {
			t.Fatal("Xray DialSystem delivered bytes different from the original ClientHello")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for the local TCP listener to receive ClientHello")
	}
}
