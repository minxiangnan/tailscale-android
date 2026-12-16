// SPDX-License-Identifier: BSD-3-Clause
package libtailscale

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

// A session ends before Android switches the underlying network. Existing
// sockets keep their original Network even after bindProcessToNetwork.
type sharingSession struct {
	mu               sync.Mutex
	ctx              context.Context
	cancel           context.CancelFunc
	upload, download atomic.Int64
}

// Process totals are monotonic across network changes. The UI samples deltas.
func (a *App) ShareUploadBytes() int64   { return a.sharing.upload.Load() }
func (a *App) ShareDownloadBytes() int64 { return a.sharing.download.Load() }

func (a *App) SetShareActive(active bool) {
	s := &a.sharing
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.cancel != nil {
		s.cancel()
	}
	s.ctx, s.cancel = nil, nil
	if active {
		s.ctx, s.cancel = context.WithCancel(context.Background())
	}
}

func (a *App) shareTCP(_, dst netip.AddrPort) (func(net.Conn), bool) {
	ip := dst.Addr().Unmap()
	if (dst.Port() != 80 && dst.Port() != 443) || !ip.IsGlobalUnicast() || ip.IsPrivate() || netip.MustParsePrefix("100.64.0.0/10").Contains(ip) {
		return nil, true
	}
	a.sharing.mu.Lock()
	ctx := a.sharing.ctx
	a.sharing.mu.Unlock()
	if ctx == nil {
		return nil, true
	}
	return func(in net.Conn) {
		defer in.Close()
		dial := net.Dialer{Timeout: 15 * time.Second, Control: func(_, _ string, c syscall.RawConn) error {
			var bound bool
			if err := c.Control(func(fd uintptr) { bound = a.appCtx.BindSocketToNetwork(int32(fd)) }); err != nil {
				return err
			}
			if !bound {
				return errors.New("selected network unavailable")
			}
			return ctx.Err()
		}}
		out, err := dial.DialContext(ctx, "tcp", dst.String())
		if err != nil {
			return
		}
		defer out.Close()
		done := make(chan struct{}, 2)
		go relayCounted(in, out, &a.sharing.download, done)
		go relayCounted(out, in, &a.sharing.upload, done)
		select {
		case <-ctx.Done():
		case <-done:
		}
	}, true
}
