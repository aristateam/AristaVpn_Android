package libv2ray

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"math/rand"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	corenet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/transport/internet"
)

const maxSniClientHelloSize = 65536

type SocketProtector interface {
	ProtectSocket(fd int32) bool
}

type socketProtectorReference struct {
	protector SocketProtector
}

type sniBypassConfiguration struct {
	enabled bool
	tags    map[string]struct{}
}

var (
	activeSocketProtector atomic.Pointer[socketProtectorReference]
	activeSniBypass       atomic.Pointer[sniBypassConfiguration]
)

func (x *CoreController) RegisterSocketProtector(protector SocketProtector) {
	if protector == nil {
		activeSocketProtector.Store(nil)
		return
	}
	activeSocketProtector.Store(&socketProtectorReference{protector: protector})
}

func (x *CoreController) ConfigureSniBypass(enabled bool, tagsJSON string) {
	var tags []string
	if err := json.Unmarshal([]byte(tagsJSON), &tags); err != nil {
		enabled = false
		tags = nil
	}
	configuration := &sniBypassConfiguration{
		enabled: enabled,
		tags:    make(map[string]struct{}, len(tags)),
	}
	for _, tag := range tags {
		if tag != "" {
			configuration.tags[tag] = struct{}{}
		}
	}
	configuration.enabled = configuration.enabled && len(configuration.tags) > 0
	activeSniBypass.Store(configuration)
}

func init() {
	if err := internet.RegisterDialerController(protectSniBypassSocket); err != nil {
		log.Printf("SNI Bypass socket controller registration failed: %v", err)
	}
	internet.UseAlternativeSystemDialer(&sniBypassSystemDialer{
		base: &internet.DefaultSystemDialer{},
	})
}

func protectSniBypassSocket(_ string, address string, raw syscall.RawConn) error {
	configuration := activeSniBypass.Load()
	if configuration == nil || !configuration.enabled {
		return nil
	}
	reference := activeSocketProtector.Load()
	if reference == nil || reference.protector == nil {
		return nil
	}

	var protectErr error
	if err := raw.Control(func(fd uintptr) {
		if !reference.protector.ProtectSocket(int32(fd)) {
			protectErr = fmt.Errorf("VpnService rejected protected socket to %s", address)
		}
	}); err != nil {
		return err
	}
	return protectErr
}

type sniBypassSystemDialer struct {
	base internet.SystemDialer
}

func (d *sniBypassSystemDialer) Dial(
	ctx context.Context,
	source corenet.Address,
	destination corenet.Destination,
	sockopt *internet.SocketConfig,
) (corenet.Conn, error) {
	conn, err := d.base.Dial(ctx, source, destination, sockopt)
	if err != nil {
		return nil, err
	}

	configuration := activeSniBypass.Load()
	outbounds := session.OutboundsFromContext(ctx)
	if configuration == nil ||
		!configuration.enabled ||
		len(outbounds) == 0 ||
		destination.Network != corenet.Network_TCP {
		return conn, nil
	}
	outbound := outbounds[len(outbounds)-1]
	if _, eligible := configuration.tags[outbound.Tag]; !eligible {
		return conn, nil
	}

	if tcpConn, ok := conn.(*corenet.TCPConn); ok {
		_ = tcpConn.SetNoDelay(true)
	}
	return &sniBypassConn{Conn: conn}, nil
}

func (d *sniBypassSystemDialer) DestIpAddress() corenet.IP {
	return d.base.DestIpAddress()
}

type sniBypassConn struct {
	corenet.Conn
	mu      sync.Mutex
	pending []byte
	done    bool
}

func (c *sniBypassConn) Write(data []byte) (int, error) {
	if len(data) == 0 {
		return 0, nil
	}

	c.mu.Lock()
	defer c.mu.Unlock()

	if c.done {
		return c.Conn.Write(data)
	}

	c.pending = append(c.pending, data...)
	if len(c.pending) > maxSniClientHelloSize {
		c.done = true
		pending := c.pending
		c.pending = nil
		if err := writeAll(c.Conn, pending); err != nil {
			return 0, err
		}
		return len(data), nil
	}

	start, end, state := locateClientHelloSni(c.pending)
	switch state {
	case clientHelloIncomplete:
		return len(data), nil
	case clientHelloFound:
		c.done = true
		pending := c.pending
		c.pending = nil
		if err := writeClientHelloShards(c.Conn, pending, start, end); err != nil {
			return 0, err
		}
		return len(data), nil
	default:
		c.done = true
		pending := c.pending
		c.pending = nil
		if err := writeAll(c.Conn, pending); err != nil {
			return 0, err
		}
		return len(data), nil
	}
}

func (c *sniBypassConn) Close() error {
	c.mu.Lock()
	defer c.mu.Unlock()

	var writeErr error
	if len(c.pending) > 0 {
		writeErr = writeAll(c.Conn, c.pending)
		c.pending = nil
	}
	closeErr := c.Conn.Close()
	if writeErr != nil {
		return writeErr
	}
	return closeErr
}

type clientHelloState uint8

const (
	clientHelloSkip clientHelloState = iota
	clientHelloIncomplete
	clientHelloFound
)

func locateClientHelloSni(data []byte) (int, int, clientHelloState) {
	if len(data) == 0 {
		return 0, 0, clientHelloIncomplete
	}

	handshake := make([]byte, 0, 4096)
	rawOffsets := make([]int, 0, 4096)
	offset := 0
	expectedHandshakeLength := -1

	for offset < len(data) {
		if len(data)-offset < 5 {
			return 0, 0, clientHelloIncomplete
		}
		if data[offset] != 22 || data[offset+1] != 3 || data[offset+2] > 4 {
			return 0, 0, clientHelloSkip
		}

		recordLength := int(data[offset+3])<<8 | int(data[offset+4])
		if recordLength <= 0 || recordLength > maxSniClientHelloSize-5 {
			return 0, 0, clientHelloSkip
		}
		recordEnd := offset + 5 + recordLength
		if len(data) < recordEnd {
			return 0, 0, clientHelloIncomplete
		}

		for index := offset + 5; index < recordEnd; index++ {
			handshake = append(handshake, data[index])
			rawOffsets = append(rawOffsets, index)
		}
		offset = recordEnd

		if len(handshake) >= 4 && expectedHandshakeLength < 0 {
			if handshake[0] != 1 {
				return 0, 0, clientHelloSkip
			}
			bodyLength := int(handshake[1])<<16 | int(handshake[2])<<8 | int(handshake[3])
			if bodyLength < 34 || bodyLength > maxSniClientHelloSize-4 {
				return 0, 0, clientHelloSkip
			}
			expectedHandshakeLength = bodyLength + 4
		}

		if expectedHandshakeLength >= 0 && len(handshake) >= expectedHandshakeLength {
			sniStart, sniEnd, state := clientHelloSniRange(handshake[:expectedHandshakeLength])
			if state != clientHelloFound {
				return 0, 0, state
			}
			if sniStart < 0 || sniEnd <= sniStart || sniEnd > len(rawOffsets) {
				return 0, 0, clientHelloSkip
			}

			sniLength := sniEnd - sniStart
			firstCount := sniLength / 3
			if firstCount < 1 {
				firstCount = 1
			}
			secondCount := (2 * sniLength) / 3
			if secondCount <= firstCount {
				secondCount = firstCount + 1
			}
			if secondCount > sniLength {
				secondCount = sniLength
			}

			firstBoundary := rawOffsets[sniStart+firstCount-1] + 1
			secondBoundary := rawOffsets[sniStart+secondCount-1] + 1
			if sniLength == 1 {
				firstBoundary = rawOffsets[sniStart]
			}
			return firstBoundary, secondBoundary, clientHelloFound
		}
	}

	return 0, 0, clientHelloIncomplete
}

func clientHelloSniRange(handshake []byte) (int, int, clientHelloState) {
	if len(handshake) < 4 || handshake[0] != 1 {
		return 0, 0, clientHelloSkip
	}
	handshakeLength := int(handshake[1])<<16 | int(handshake[2])<<8 | int(handshake[3])
	if handshakeLength < 34 || handshakeLength+4 > len(handshake) {
		return 0, 0, clientHelloSkip
	}

	body := handshake[4 : 4+handshakeLength]
	offset := 34
	if offset >= len(body) {
		return 0, 0, clientHelloSkip
	}

	sessionIDLength := int(body[offset])
	offset++
	if sessionIDLength > len(body)-offset {
		return 0, 0, clientHelloSkip
	}
	offset += sessionIDLength

	if len(body)-offset < 2 {
		return 0, 0, clientHelloSkip
	}
	cipherLength := int(body[offset])<<8 | int(body[offset+1])
	offset += 2
	if cipherLength < 2 || cipherLength%2 != 0 || cipherLength > len(body)-offset {
		return 0, 0, clientHelloSkip
	}
	offset += cipherLength

	if offset >= len(body) {
		return 0, 0, clientHelloSkip
	}
	compressionLength := int(body[offset])
	offset++
	if compressionLength == 0 || compressionLength > len(body)-offset {
		return 0, 0, clientHelloSkip
	}
	offset += compressionLength

	if offset == len(body) || len(body)-offset < 2 {
		return 0, 0, clientHelloSkip
	}
	extensionsLength := int(body[offset])<<8 | int(body[offset+1])
	offset += 2
	if extensionsLength != len(body)-offset {
		return 0, 0, clientHelloSkip
	}
	extensionsEnd := offset + extensionsLength

	for offset < extensionsEnd {
		if extensionsEnd-offset < 4 {
			return 0, 0, clientHelloSkip
		}
		extensionType := int(body[offset])<<8 | int(body[offset+1])
		extensionLength := int(body[offset+2])<<8 | int(body[offset+3])
		offset += 4
		if extensionLength > extensionsEnd-offset {
			return 0, 0, clientHelloSkip
		}

		if extensionType == 0 {
			if extensionLength < 2 {
				return 0, 0, clientHelloSkip
			}
			listLength := int(body[offset])<<8 | int(body[offset+1])
			if listLength != extensionLength-2 {
				return 0, 0, clientHelloSkip
			}
			cursor := offset + 2
			end := offset + extensionLength
			for cursor < end {
				if end-cursor < 3 {
					return 0, 0, clientHelloSkip
				}
				nameType := body[cursor]
				nameLength := int(body[cursor+1])<<8 | int(body[cursor+2])
				cursor += 3
				if nameLength == 0 || nameLength > end-cursor {
					return 0, 0, clientHelloSkip
				}
				if nameType == 0 {
					name := body[cursor : cursor+nameLength]
					if !validSni(name) {
						return 0, 0, clientHelloSkip
					}
					return 4 + cursor, 4 + cursor + nameLength, clientHelloFound
				}
				cursor += nameLength
			}
			return 0, 0, clientHelloSkip
		}
		offset += extensionLength
	}

	return 0, 0, clientHelloSkip
}

func validSni(name []byte) bool {
	if len(name) == 0 || len(name) > 253 {
		return false
	}
	labelLength := 0
	labelStartsWithHyphen := false
	var previous byte
	for index, value := range name {
		if value == '.' {
			if labelLength == 0 || previous == '-' {
				return false
			}
			labelLength = 0
			labelStartsWithHyphen = false
			previous = value
			continue
		}
		if !((value >= 'a' && value <= 'z') ||
			(value >= 'A' && value <= 'Z') ||
			(value >= '0' && value <= '9') ||
			value == '-') {
			return false
		}
		if labelLength == 0 && value == '-' {
			labelStartsWithHyphen = true
		}
		labelLength++
		if labelLength > 63 || labelStartsWithHyphen {
			return false
		}
		previous = value
		if index == len(name)-1 && previous == '-' {
			return false
		}
	}
	return labelLength > 0
}

func writeClientHelloShards(conn corenet.Conn, data []byte, firstBoundary, secondBoundary int) error {
	if firstBoundary <= 0 || secondBoundary < firstBoundary || secondBoundary > len(data) {
		return writeAll(conn, data)
	}

	boundaries := []int{firstBoundary, secondBoundary, len(data)}
	previous := 0
	for index, boundary := range boundaries {
		if boundary <= previous {
			continue
		}
		if err := writeAll(conn, data[previous:boundary]); err != nil {
			return err
		}
		previous = boundary
		if index < len(boundaries)-1 && previous < len(data) {
			time.Sleep(time.Duration(8+rand.Intn(13)) * time.Millisecond)
		}
	}
	if previous < len(data) {
		return writeAll(conn, data[previous:])
	}
	return nil
}

func writeAll(conn corenet.Conn, data []byte) error {
	for len(data) > 0 {
		written, err := conn.Write(data)
		if err != nil {
			return err
		}
		if written <= 0 {
			return io.ErrShortWrite
		}
		data = data[written:]
	}
	return nil
}
