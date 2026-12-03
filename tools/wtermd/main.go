// wtermd — PTY <-> NDJSON bridge for the OpenCode Android container.
//
// It allocates a pty, spawns proot inside an Alpine rootfs, and relays bytes
// between the pty and the Android app over stdin/stdout using newline-delimited
// JSON. No network sockets, no CGO: a single static arm64 binary.
//
// Protocol
//   in : {"t":"in","d":"<base64>"}      keyboard bytes
//        {"t":"resize","c":120,"r":40}  terminal size
//        {"t":"kill"}                   terminate session
//   out: {"t":"started","pid":N}
//        {"t":"out","d":"<base64>"}
//        {"t":"exit","code":N}
//        {"t":"err","msg":"..."}
package main

import (
	"bufio"
	"encoding/base64"
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"unsafe"
)

const (
	tiocsptlck = 0x40045431
	tiocgptn   = 0x80045430
	tiocswinsz = 0x5414
)

type inMsg struct {
	T string `json:"t"`
	D string `json:"d"`
	C int    `json:"c"`
	R int    `json:"r"`
}

type outMsg struct {
	T    string `json:"t"`
	D    string `json:"d,omitempty"`
	Code int    `json:"code,omitempty"`
	PID  int    `json:"pid,omitempty"`
	Msg  string `json:"msg,omitempty"`
}

var (
	outMu  sync.Mutex
	outBuf = bufio.NewWriterSize(os.Stdout, 256*1024)
)

func emit(m outMsg) {
	b, err := json.Marshal(m)
	if err != nil {
		return
	}
	outMu.Lock()
	outBuf.Write(b)
	outBuf.WriteByte('\n')
	outBuf.Flush()
	outMu.Unlock()
}

func ioctl(fd, req, arg uintptr) error {
	_, _, errno := syscall.Syscall(syscall.SYS_IOCTL, fd, req, arg)
	if errno != 0 {
		return errno
	}
	return nil
}

type winsize struct {
	Row, Col, Xpixel, Ypixel uint16
}

func setWinsize(f *os.File, cols, rows int) error {
	if cols < 1 || rows < 1 {
		return nil
	}
	ws := winsize{Row: uint16(rows), Col: uint16(cols)}
	return ioctl(f.Fd(), tiocswinsz, uintptr(unsafe.Pointer(&ws)))
}

// openPty allocates a pseudo terminal pair via /dev/ptmx + /dev/pts/N.
func openPty(cols, rows int) (*os.File, *os.File, error) {
	master, err := os.OpenFile("/dev/ptmx", os.O_RDWR|syscall.O_NOCTTY, 0)
	if err != nil {
		return nil, nil, fmt.Errorf("open /dev/ptmx: %w", err)
	}
	var unlock int32
	if err := ioctl(master.Fd(), tiocsptlck, uintptr(unsafe.Pointer(&unlock))); err != nil {
		master.Close()
		return nil, nil, fmt.Errorf("unlockpt: %w", err)
	}
	var ptn uint32
	if err := ioctl(master.Fd(), tiocgptn, uintptr(unsafe.Pointer(&ptn))); err != nil {
		master.Close()
		return nil, nil, fmt.Errorf("ptsname: %w", err)
	}
	slavePath := "/dev/pts/" + strconv.Itoa(int(ptn))
	slave, err := os.OpenFile(slavePath, os.O_RDWR|syscall.O_NOCTTY, 0)
	if err != nil {
		master.Close()
		return nil, nil, fmt.Errorf("open %s: %w", slavePath, err)
	}
	setWinsize(master, cols, rows)
	return master, slave, nil
}

func main() {
	root := flag.String("root", "", "path to the unpacked rootfs")
	prootPath := flag.String("proot", "", "path to the proot binary")
	loader := flag.String("loader", "", "path to the proot loader (--link2symlink)")
	libDir := flag.String("libdir", "", "directory holding libtalloc / libandroid-shmem")
	tmpDir := flag.String("tmpdir", "", "writable tmp dir for proot")
	home := flag.String("home", "", "host dir bind-mounted on /root")
	sdcard := flag.String("sdcard", "", "optional host dir bind-mounted on /sdcard")
	extraBind := flag.String("bind", "", "extra bind mounts, 'host:guest;host2:guest2'")
	workdir := flag.String("workdir", "/root", "initial cwd inside the container")
	shell := flag.String("shell", "/bin/sh", "login shell inside the container")
	cols := flag.Int("cols", 80, "initial columns")
	rows := flag.Int("rows", 24, "initial rows")
	flag.Parse()

	// Child env: order matters, later entries win.
	env := []string{
		"PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
		"HOME=/root",
		"USER=root",
		"SHELL=" + *shell,
		"TERM=xterm-256color",
		"COLORTERM=truecolor",
		"LANG=C.UTF-8",
		"LC_ALL=C.UTF-8",
		"TERMUX_VERSION=0.118",
		"PROOT_NO_SECCOMP=1",
	}
	if *tmpDir != "" {
		os.MkdirAll(*tmpDir, 0o755)
		env = append(env, "PROOT_TMP_DIR="+*tmpDir, "TMPDIR="+*tmpDir)
	}
	if *loader != "" {
		env = append(env, "PROOT_LOADER="+*loader)
	}
	if *libDir != "" {
		env = append(env, "LD_LIBRARY_PATH="+*libDir)
	}
	// Keep a few host values the runtime may want.
	for _, k := range []string{"ANDROID_ROOT", "ANDROID_DATA", "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT", "EXTERNAL_STORAGE"} {
		if v, ok := os.LookupEnv(k); ok {
			env = append(env, k+"="+v)
		}
	}

	args := []string{
		"--kill-on-exit",
		"-0",
		"-r", *root,
		"-w", *workdir,
		"-b", "/dev",
		"-b", "/proc",
		"-b", "/sys",
		"-b", "/dev/urandom:/dev/random",
		"--link2symlink",
	}
	if *home != "" {
		os.MkdirAll(*home, 0o755)
		args = append(args, "-b", *home+":/root")
	}
	if *sdcard != "" {
		if st, err := os.Stat(*sdcard); err == nil && st.IsDir() {
			args = append(args, "-b", *sdcard+":/sdcard")
		}
	}
	if *extraBind != "" {
		for _, pair := range strings.Split(*extraBind, ";") {
			pair = strings.TrimSpace(pair)
			if pair == "" {
				continue
			}
			parts := strings.SplitN(pair, ":", 2)
			if len(parts) != 2 {
				continue
			}
			if _, err := os.Stat(parts[0]); err == nil {
				args = append(args, "-b", pair)
			}
		}
	}
	args = append(args, *shell, "-l")

	master, slave, err := openPty(*cols, *rows)
	if err != nil {
		// Fall back to a plain pipe-less pty via script(1) is not possible; report.
		emit(outMsg{T: "err", Msg: "pty: " + err.Error()})
		os.Exit(3)
	}

	cmd := exec.Command(*prootPath, args...)
	// proot inspects argv[0]; keep it stable.
	cmd.Args[0] = "proot"
	cmd.Stdin = slave
	cmd.Stdout = slave
	cmd.Stderr = slave
	cmd.Env = env
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true, Setctty: true, Ctty: 0}
	if err := cmd.Start(); err != nil {
		emit(outMsg{T: "err", Msg: "exec proot: " + err.Error()})
		os.Exit(4)
	}
	slave.Close()
	emit(outMsg{T: "started", PID: cmd.Process.Pid})

	// pty -> app
	go func() {
		buf := make([]byte, 16*1024)
		for {
			n, rerr := master.Read(buf)
			if n > 0 {
				emit(outMsg{T: "out", D: base64.StdEncoding.EncodeToString(buf[:n])})
			}
			if rerr != nil {
				return
			}
		}
	}()

	// app -> pty
	go func() {
		sc := bufio.NewScanner(os.Stdin)
		sc.Buffer(make([]byte, 64*1024), 8*1024*1024)
		for sc.Scan() {
			line := sc.Bytes()
			if len(line) == 0 {
				continue
			}
			var m inMsg
			if err := json.Unmarshal(line, &m); err != nil {
				continue
			}
			switch m.T {
			case "in":
				if b, derr := base64.StdEncoding.DecodeString(m.D); derr == nil && len(b) > 0 {
					master.Write(b)
				}
			case "resize":
				setWinsize(master, m.C, m.R)
			case "kill":
				if cmd.Process != nil {
					cmd.Process.Signal(syscall.SIGTERM)
				}
			}
		}
	}()

	code := 0
	if werr := cmd.Wait(); werr != nil {
		if ee, ok := werr.(*exec.ExitError); ok {
			if ws, ok2 := ee.Sys().(syscall.WaitStatus); ok2 && ws.Signaled() {
				code = 128 + int(ws.Signal())
			} else {
				code = ee.ExitCode()
			}
		} else {
			code = 1
		}
	}
	// Give the reader a moment to drain pending output.
	master.Close()
	emit(outMsg{T: "exit", Code: code})
	_ = filepath.Separator
}
