// Static offline guest supervisor. Only executed inside the disposable container.
package main

import (
	"bufio"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
)

type input struct {
	Entry       string          `json:"entrypoint"`
	Attachments json.RawMessage `json:"attachments"`
	Workspace   string          `json:"workspace"`
}

func check(err error) {
	if err != nil {
		panic("sandbox guest failed")
	}
}
func send(frame any) {
	b, err := json.Marshal(frame)
	check(err)
	_, err = fmt.Printf("\x1eSTUDIO:%s\n", b)
	check(err)
}
func save(dir string, export bool) {
	n, total := 0, 0
	check(filepath.WalkDir(dir, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		name, err := filepath.Rel(dir, path)
		if err != nil {
			return err
		}
		if d.IsDir() {
			return nil
		}
		info, err := d.Info()
		if err != nil {
			return err
		}
		n++
		total += int(info.Size())
		if !info.Mode().IsRegular() || info.Size() > 1<<20 || total > 16<<20 || n > 128 ||
			len(name) > 255 || strings.Count(name, "/") >= 12 {
			return errors.New("unsupported workspace entry")
		}
		data, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		if export {
			send(map[string]any{"id": "export", "outputKey": name, "contentBase64": data, "sha256": fmt.Sprintf("%x", sha256.Sum256(data))})
			var reply struct{ ID, Error string }
			check(json.NewDecoder(os.Stdin).Decode(&reply))
			if reply.ID != "export" || reply.Error != "" {
				panic("output rejected")
			}
		} else {
			send(map[string]any{"snapshotPath": name, "contentBase64": data})
		}
		return nil
	}))
}

func main() {
	line, err := bufio.NewReader(os.Stdin).ReadBytes('\n')
	check(err)
	var job input
	check(json.Unmarshal(line, &job))
	const root = "/tmp/workspace"
	check(os.Mkdir(root, 0700))
	check(os.Mkdir("/tmp/outputs", 0700))
	check(os.Chdir(root))
	if job.Workspace != "" {
		b, err := os.ReadFile("/previous.json")
		check(err)
		var files map[string][]byte
		check(json.Unmarshal(b, &files))
		for name, data := range files {
			if !filepath.IsLocal(name) || filepath.Clean(name) != name {
				panic("invalid snapshot")
			}
			check(os.MkdirAll(filepath.Dir(name), 0700))
			check(os.WriteFile(name, data, 0600))
		}
		path := "scripts/" + job.Workspace + "/" + job.Entry
		if !filepath.IsLocal(path) || filepath.Base(job.Entry) != job.Entry {
			panic("invalid program")
		}
		check(os.MkdirAll(filepath.Dir(path), 0700))
		src, err := os.ReadFile("/skill/" + job.Entry)
		check(err)
		check(os.WriteFile(path, src, 0600))
	}
	var cmd *exec.Cmd
	switch job.Entry {
	case "main.cjs":
		cmd = exec.Command("/usr/local/bin/node", "/skill/main.cjs")
	case "Main.java":
		cmd = exec.Command("/opt/java/openjdk/bin/java", "-XX:ActiveProcessorCount=1", "-Xmx240m",
			"-Djava.awt.headless=true", "-Dlog4j.provider=org.apache.logging.log4j.simple.internal.SimpleProvider",
			"-cp", "/opt/studio/lib/*", "/skill/Main.java")
	case "main.sh":
		cmd = exec.Command("/bin/sh", "/skill/main.sh")
	default:
		if !strings.HasSuffix(job.Entry, ".py") {
			panic("unsupported language")
		}
		cmd = exec.Command("/usr/local/bin/python", "-I", "-B", "/opt/studio/runner.py")
		check(os.Setenv("STUDIO_JOB", string(line)))
		cmd.Stdin = os.Stdin
	}
	check(os.Setenv("HOME", "/tmp"))
	if job.Attachments != nil {
		check(os.Setenv("STUDIO_ATTACHMENTS", string(job.Attachments)))
	}
	cmd.Stdout = os.Stdout
	cmd.Stderr = os.Stderr
	if err := cmd.Run(); err != nil {
		var exitErr *exec.ExitError
		if errors.As(err, &exitErr) {
			if status, ok := exitErr.Sys().(syscall.WaitStatus); ok && status.Signaled() {
				os.Exit(128 + int(status.Signal()))
			}
			code := exitErr.ExitCode()
			if code > 0 {
				os.Exit(code)
			}
		}
		os.Exit(126)
	}
	// Terminate a partial last line before the private framing protocol.
	if job.Workspace != "" || job.Attachments != nil {
		fmt.Println()
	}
	if job.Attachments != nil {
		save("/tmp/outputs", true)
	}
	if job.Workspace != "" {
		save(root, false)
		send(map[string]any{"snapshotComplete": true})
	}
}
