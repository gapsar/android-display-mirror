// provides gomobile bindings for doubletake
package airplaylib

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"strings"
	"sync"
	"time"

	"doubletake/internal/airplay"
)

type Device struct {
	Name     string
	IP       string
	Port     int
	DeviceID string
}

type EventHandler interface {
	OnDeviceFound(deviceJSON string)
	OnConnected()
	OnDisconnected(err string)
	OnPinRequired()
	OnError(err string)
	OnLog(msg string)
}

type Session struct {
	mu      sync.Mutex
	client  *airplay.AirPlayClient
	mirror  *airplay.MirrorSession
	handler EventHandler
	cancel  context.CancelFunc
	pinCh   chan string

	pipeW        *io.PipeWriter
	firstSendLog bool
	sessionStart time.Time

	audioW       *io.PipeWriter
	audioCapture *airplay.AudioCapture

	airplay1Stored bool
	airplay1Width  int
	airplay1Height int

	streamWidth  int
	streamHeight int

	raopPort int
	noAudio  bool

	videoLead time.Duration
}

// how far in the future frames are scheduled when no audio is sent; the receiver uses it to absorb wifi jitter
func (s *Session) SetVideoLeadMs(ms int) {
	s.mu.Lock()
	s.videoLead = time.Duration(ms) * time.Millisecond
	s.mu.Unlock()
}

// SendFrame for a frame captured ageMs ago, so frames that queued behind a stall keep their original spacing
func (s *Session) SendFrameAged(annexBData []byte, isKeyframe bool, ageMs int) {
	s.mu.Lock()
	m, lead := s.mirror, s.videoLead
	s.mu.Unlock()
	if m != nil && lead > 0 && !airplay.AirPlay1Mode {
		m.SetVideoLead(max(lead-time.Duration(ageMs)*time.Millisecond, 5*time.Millisecond))
	}
	s.SendFrame(annexBData, isKeyframe)
	// the pipe takes this delimiter only once the frame has been stamped and sent, so the next lead cannot apply to it
	s.mu.Lock()
	w := s.pipeW
	s.mu.Unlock()
	if w != nil && !airplay.AirPlay1Mode {
		_, _ = w.Write(frameEnd[:len(frameEnd)/2])
	}
}

// when disabled no audio is captured or sent, so sound stays on the phone (or its bluetooth output)
func (s *Session) SetAudioEnabled(enabled bool) {
	s.mu.Lock()
	s.noAudio = !enabled
	s.mu.Unlock()
}

// the h264 parser only releases a NAL once the next start code arrives, which holds every frame back until the following one
// two access unit delimiters close the frame right away
var frameEnd = []byte{0, 0, 0, 1, 0x09, 0xf0, 0, 0, 0, 1, 0x09, 0xf0}

// encode resolution (receiver display when known), read by the Android side
func (s *Session) StreamWidth() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.streamWidth
}

func (s *Session) StreamHeight() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.streamHeight
}

// airplay1's software decoder needs landscape, <=1280x720, even dimensions
func clampAirPlay1(w, h int) (int, int) {
	if h > w {
		w, h = h, w
	}
	if w > 1280 {
		h = h * 1280 / w
		w = 1280
	}
	if h > 720 {
		w = w * 720 / h
		h = 720
	}
	return w &^ 1, h &^ 1
}

// protocol milestones only: no per-frame lines, no key material
func debugLineForUI(msg string) bool {
	for _, p := range []string{"[EVENT]", "[DATA-READ]", "[SETUP] audio stream response", "[SETUP] video stream response", "[SETUP] data channel", "[SETUP] receiver", "[SETUP] audio stream", "[TEARDOWN]"} {
		if strings.HasPrefix(msg, p) && !strings.Contains(msg, "shk") {
			return true
		}
	}
	return false
}

func NewSession(handler EventHandler) *Session {
	return &Session{handler: handler}
}

func (s *Session) logf(format string, args ...interface{}) {
	s.handler.OnLog(fmt.Sprintf(format, args...))
}

func (s *Session) Discover(durationMs int) {
	go func() {
		timeout := time.Duration(durationMs) * time.Millisecond
		ctx, cancel := context.WithTimeout(context.Background(), timeout)
		defer cancel()

		devices, err := airplay.DiscoverAirPlayDevices(ctx)
		if err != nil {
			s.handler.OnError("discover: " + err.Error())
			return
		}
		for _, d := range devices {
			dev := Device{Name: d.Name, IP: d.IP, Port: d.Port, DeviceID: d.DeviceID}
			data, _ := json.Marshal(dev)
			s.handler.OnDeviceFound(string(data))
		}
	}()
}

func (s *Session) Connect(host string, port int, width int, height int, fps int) {
	go func() {
		s.mu.Lock()
		if s.cancel != nil {
			s.cancel()
		}
		ctx, cancel := context.WithCancel(context.Background())
		s.cancel = cancel
		s.pinCh = make(chan string, 1)
		s.mu.Unlock()

		airplay.DebugMode = true
		airplay.DebugHook = func(msg string) {
			if debugLineForUI(msg) {
				s.handler.OnLog(msg)
			}
		}
		// cmd/doubletake default; 1ms library default gives Apple no jitter budget
		airplay.SetTargetLatency(100 * time.Millisecond)
		client := airplay.NewAirPlayClient(host, port)
		if err := client.Connect(ctx); err != nil {
			s.handler.OnError("connect: " + err.Error())
			return
		}

		s.mu.Lock()
		s.client = client
		s.mu.Unlock()

		// match the receiver's display; airplay1 keeps caller dims + clamp
		if airplay.AirPlay1Mode {
			width, height = clampAirPlay1(width, height)
		} else {
			paired, info, err := s.setupAirPlay2(ctx, client, host, port)
			if err != nil {
				return
			}
			client = paired
			// legacy receivers take any size up to their display, so a smaller output setting is honored
			if rw, rh := info.DisplaySize(); rw > 0 && rh > 0 && !(info.PrefersLegacyPairing() && width > 0 && height > 0 && width < rw && height < rh) {
				s.logf("[AIRPLAY] using receiver display %dx%d (caller requested %dx%d)", rw, rh, width, height)
				width, height = rw, rh
			}
		}
		s.mu.Lock()
		s.streamWidth = width
		s.streamHeight = height
		s.mu.Unlock()

		s.logf("[AIRPLAY] setting up mirror session %dx%d@%d (airplay1=%v)", width, height, fps, airplay.AirPlay1Mode)
		var mirror *airplay.MirrorSession
		var setupErr error
		if airplay.AirPlay1Mode {
			mirror, setupErr = client.SetupMirrorAirPlay1(ctx)
			// reprompt
			for errors.Is(setupErr, airplay.ErrAirPlay1PasswordRequired) {
				s.logf("[AIRPLAY] receiver requires password")
				password, err := s._credential(ctx, client, false)
				if err != nil {
					return
				}
				client.SetPassword(password)
				mirror, setupErr = client.SetupMirrorAirPlay1(ctx)
			}
		} else {
			mirror, setupErr = client.SetupMirror(ctx, airplay.StreamConfig{FPS: fps})
		}
		if setupErr != nil {
			s.handler.OnError("setup_mirror: " + setupErr.Error())
			client.Close()
			return
		}
		s.logf("[AIRPLAY] mirror session ready, data port=%d", mirror.DataPort)

		s.mu.Lock()
		noAudio := s.noAudio
		s.mu.Unlock()
		if noAudio && !airplay.AirPlay1Mode {
			s.mu.Lock()
			if s.videoLead == 0 {
				s.videoLead = 10 * time.Millisecond
			}
			mirror.SetVideoLead(s.videoLead)
			s.mu.Unlock()
		}

		pipeR, pipeW := io.Pipe()

		s.mu.Lock()
		s.mirror = mirror
		s.pipeW = pipeW
		s.sessionStart = time.Now()
		s.airplay1Stored = false
		s.firstSendLog = false
		s.mu.Unlock()

		go func() {
			var streamErr error
			if airplay.AirPlay1Mode {
				streamErr = mirror.StreamFramesAirPlay1(ctx, pipeR)
			} else {
				streamErr = mirror.StreamFrames(ctx, pipeR, 0)
			}
			if streamErr != nil {
				s.logf("[AIRPLAY] frame forwarder ended: %v", streamErr)
			}
			s.handler.OnDisconnected(fmt.Sprintf("%v", streamErr))
		}()

		// StreamAudio reads only after first video frame, so this pipe backpressures until then
		if noAudio {
			s.logf("[AIRPLAY] audio streaming is off")
		} else if mirror.HasAudio() {
			capture, audioW := airplay.NewPipeAudioCapture()
			s.mu.Lock()
			s.audioCapture = capture
			s.audioW = audioW
			s.mu.Unlock()
			go func() {
				if err := mirror.StreamAudio(ctx, capture, mirror.AudioStream()); err != nil && ctx.Err() == nil {
					s.logf("[AIRPLAY] audio forwarder ended: %v", err)
				}
				// forwarder no longer reads: close pipe or SendAudio blocks forever in unbuffered write
				s.mu.Lock()
				w, c := s.audioW, s.audioCapture
				s.audioW, s.audioCapture = nil, nil
				s.mu.Unlock()
				if w != nil {
					airplay.StopPipeAudioCapture(c, w)
				}
			}()
			s.logf("[AIRPLAY] audio stream negotiated")
		} else {
			s.logf("[AIRPLAY] receiver negotiated no audio stream")
		}

		s.handler.OnConnected()
	}()
}

// wait until UI gives a code
func (s *Session) _credential(ctx context.Context, client *airplay.AirPlayClient, reveal bool) (string, error) {
	if reveal {
		if err := client.StartPINDisplay(); err != nil {
			s.logf("[AIRPLAY] StartPINDisplay failed: %v", err)
		}
	}
	s.handler.OnPinRequired()
	select {
	case p := <-s.pinCh:
		return p, nil
	case <-ctx.Done():
		client.Close()
		return "", ctx.Err()
	}
}

func (s *Session) SubmitPin(pin string) {
	s.mu.Lock()
	ch := s.pinCh
	s.mu.Unlock()
	if ch == nil {
		return
	}
	select {
	case ch <- pin:
	default:
	}
}

func (s *Session) SendFrame(annexBData []byte, isKeyframe bool) {
	s.mu.Lock()
	w := s.pipeW
	firstLog := !s.firstSendLog
	if firstLog {
		s.firstSendLog = true
	}
	needStore := airplay.AirPlay1Mode && !s.airplay1Stored
	if needStore {
		s.airplay1Stored = true
	}
	frameWidth, frameHeight := s.airplay1Width, s.airplay1Height
	tsMillis := time.Since(s.sessionStart).Milliseconds()
	s.mu.Unlock()
	if w == nil {
		return
	}
	if firstLog {
		dumpN := len(annexBData)
		if dumpN > 32 {
			dumpN = 32
		}
		s.logf("[AIRPLAY] first SendFrame: %d bytes, keyframe=%v, leading hex=%x", len(annexBData), isKeyframe, annexBData[:dumpN])
	}

	if airplay.AirPlay1Mode {
		s.sendFrameAirPlay1(w, annexBData, needStore, frameWidth, frameHeight, uint64(tsMillis))
		return
	}
	// AirPlay 2: StreamFrames on the reader side does NAL parsing, AVCC wrapping, codec-frame packetization and ChaCha20 encryption, so the sender just dumps raw Annex-B into the pipe
	if _, err := w.Write(append(annexBData[:len(annexBData):len(annexBData)], frameEnd...)); err != nil {
		s.logf("[AIRPLAY] pipe write error: %v", err)
	}
}

// airplay1 never negotiates one
func (s *Session) HasAudio() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.audioW != nil
}

// interleaved S16LE 44.1kHz stereo PCM
func (s *Session) SendAudio(pcm []byte) {
	s.mu.Lock()
	w := s.audioW
	s.mu.Unlock()
	if w == nil {
		return
	}
	if _, err := w.Write(pcm); err != nil {
		s.logf("[AIRPLAY] audio pipe write error: %v", err)
	}
}

func (s *Session) Disconnect() {
	s.mu.Lock()
	defer s.mu.Unlock()

	if s.pipeW != nil {
		s.pipeW.Close()
		s.pipeW = nil
	}
	if s.audioW != nil {
		airplay.StopPipeAudioCapture(s.audioCapture, s.audioW)
		s.audioW = nil
		s.audioCapture = nil
	}
	if s.cancel != nil {
		s.cancel()
		s.cancel = nil
	}
	if s.mirror != nil {
		s.mirror.Close()
		s.mirror = nil
	}
	if s.client != nil {
		s.client.Close()
		s.client = nil
	}
}
