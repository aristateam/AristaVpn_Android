package libv2ray

import (
	"bytes"
	"io"
	"net"
	"testing"
	"time"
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

func TestSniBypassSplitsClientHelloWithoutChangingBytes(t *testing.T) {
	hello := testClientHello("example.com")
	underlying := &recordingConn{}
	conn := &sniBypassConn{Conn: underlying}

	written, err := conn.Write(hello)
	if err != nil {
		t.Fatalf("Write returned error: %v", err)
	}
	if written != len(hello) {
		t.Fatalf("Write returned %d, want %d", written, len(hello))
	}
	if !bytes.Equal(underlying.buffer.Bytes(), hello) {
		t.Fatal("sharded ClientHello bytes differ from original")
	}
	if len(underlying.writes) < 2 {
		t.Fatalf("expected multiple TCP writes, got %d", len(underlying.writes))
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
	if len(underlying.writes) < 2 {
		t.Fatalf("expected sharded writes, got %d", len(underlying.writes))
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
	record := []byte{22, 3, 1, byte(len(handshake) >> 8), byte(len(handshake))}
	return append(record, handshake...)
}
