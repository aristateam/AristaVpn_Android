package libv2ray

import (
	"context"
	"encoding/json"
	"io"
	"math/rand"
	"sync"
	"sync/atomic"
	"time"

	corenet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/transport/internet"
)

const maxSniClientHelloSize = 65536

type sniBypassConfiguration struct {
	enabled bool
	tags    map[string]struct{}
}

var activeSniBypass atomic.Pointer[sniBypassConfiguration]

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
	internet.UseAlternativeSystemDialer(&sniBypassSystemDialer{
		base: &internet.DefaultSystemDialer{},
	})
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
	if outbound == nil {
		return conn, nil
	}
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

	cut, state := locateClientHelloSni(c.pending)
	switch state {
	case clientHelloIncomplete:
		return len(data), nil
	case clientHelloFound:
		c.done = true
		pending := c.pending
		c.pending = nil
		if err := writeClientHelloShards(c.Conn, pending, cut); err != nil {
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

func locateClientHelloSni(data []byte) (int, clientHelloState) {
	if len(data) == 0 {
		return 0, clientHelloIncomplete
	}
	if data[0] != 22 || (len(data) >= 2 && data[1] != 3) || (len(data) >= 3 && data[2] > 4) {
		return 0, clientHelloSkip
	}
	if len(data) < 5 {
		return 0, clientHelloIncomplete
	}

	handshake := make([]byte, 0, 4096)
	rawOffsets := make([]int, 0, 4096)
	offset := 0
	expectedHandshakeLength := -1

	for offset < len(data) {
		if len(data)-offset < 5 {
			return 0, clientHelloIncomplete
		}
		if data[offset] != 22 || data[offset+1] != 3 || data[offset+2] > 4 {
			return 0, clientHelloSkip
		}

		recordLength := int(data[offset+3])<<8 | int(data[offset+4])
		if recordLength <= 0 || recordLength > maxSniClientHelloSize-5 {
			return 0, clientHelloSkip
		}
		recordEnd := offset + 5 + recordLength
		if len(data) < recordEnd {
			return 0, clientHelloIncomplete
		}

		for index := offset + 5; index < recordEnd; index++ {
			handshake = append(handshake, data[index])
			rawOffsets = append(rawOffsets, index)
		}
		offset = recordEnd

		if len(handshake) >= 4 && expectedHandshakeLength < 0 {
			if handshake[0] != 1 {
				return 0, clientHelloSkip
			}
			bodyLength := int(handshake[1])<<16 | int(handshake[2])<<8 | int(handshake[3])
			if bodyLength < 34 || bodyLength > maxSniClientHelloSize-4 {
				return 0, clientHelloSkip
			}
			expectedHandshakeLength = bodyLength + 4
		}

		if expectedHandshakeLength >= 0 && len(handshake) >= expectedHandshakeLength {
			_, sniEnd, state := clientHelloSniRange(handshake[:expectedHandshakeLength])
			if state != clientHelloFound {
				return 0, state
			}
			if sniEnd <= 0 || sniEnd > len(rawOffsets) {
				return 0, clientHelloSkip
			}

			cut := len(data)
			if paddingEnd := sniEnd + 4; paddingEnd <= len(rawOffsets) {
				cut = rawOffsets[paddingEnd-1] + 1
			}
			return cut, clientHelloFound
		}
	}

	return 0, clientHelloIncomplete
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
	sniStart, sniEnd := -1, -1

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
		if extensionType == 0xfe0d {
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
					if sniStart >= 0 || !validSni(body[cursor:cursor+nameLength]) {
						return 0, 0, clientHelloSkip
					}
					sniStart = 4 + cursor
					sniEnd = sniStart + nameLength
				}
				cursor += nameLength
			}
		}
		offset += extensionLength
	}

	if sniStart >= 0 && sniEnd > sniStart {
		return sniStart, sniEnd, clientHelloFound
	}
	return 0, 0, clientHelloSkip
}

func validSni(name []byte) bool {
	if len(name) == 0 || len(name) > 253 || corenet.ParseIP(string(name)) != nil {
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

type sniShardSegment struct {
	data  []byte
	delay time.Duration
}

func planSniShardSegments(data []byte, cut int) []sniShardSegment {
	if len(data) == 0 {
		return nil
	}
	if cut <= 0 || cut > len(data) {
		return []sniShardSegment{{data: append([]byte(nil), data...)}}
	}

	segments := make([]sniShardSegment, 0, cut/5+1)
	offset := 0
	for offset < cut {
		remaining := cut - offset
		chunkSize := remaining
		if remaining > 8 {
			chunkSize = 3 + rand.Intn(6)
			if remaining-chunkSize < 3 {
				adjusted := remaining - 3
				if adjusted >= 3 && adjusted <= 8 {
					chunkSize = adjusted
				}
			}
		}

		end := offset + chunkSize
		segment := sniShardSegment{data: append([]byte(nil), data[offset:end]...)}
		if end < len(data) {
			segment.delay = time.Duration(2+rand.Intn(7)) * time.Millisecond
		}
		segments = append(segments, segment)
		offset = end
	}

	if offset < len(data) {
		segments = append(segments, sniShardSegment{data: append([]byte(nil), data[offset:]...)})
	}

	const pacingBudget = 100 * time.Millisecond
	var totalDelay time.Duration
	for _, segment := range segments {
		totalDelay += segment.delay
	}
	if totalDelay > pacingBudget {
		scale := float64(pacingBudget) / float64(totalDelay)
		for index := range segments {
			segments[index].delay = time.Duration(float64(segments[index].delay) * scale)
		}
	}
	return segments
}

func writeClientHelloShards(conn corenet.Conn, data []byte, cut int) error {
	segments := planSniShardSegments(data, cut)
	if len(segments) == 0 {
		return nil
	}

	const pacingBudget = 100 * time.Millisecond
	started := time.Now()
	for _, segment := range segments {
		if err := writeAll(conn, segment.data); err != nil {
			return err
		}
		if segment.delay > 0 {
			remaining := pacingBudget - time.Since(started)
			if remaining > 0 {
				delay := segment.delay
				if delay > remaining {
					delay = remaining
				}
				time.Sleep(delay)
			}
		}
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
