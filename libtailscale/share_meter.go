// SPDX-License-Identifier: BSD-3-Clause
package libtailscale

import (
	"io"
	"sync/atomic"
)

type meteredWriter struct {
	dst   io.Writer
	total *atomic.Int64
}

func (w meteredWriter) Write(p []byte) (int, error) {
	n, err := w.dst.Write(p)
	w.total.Add(int64(n))
	return n, err
}

func relayCounted(dst io.Writer, src io.Reader, total *atomic.Int64, done chan<- struct{}) {
	io.Copy(meteredWriter{dst, total}, src)
	done <- struct{}{}
}
