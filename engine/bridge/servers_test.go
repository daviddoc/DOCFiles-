package bridge

import (
	"crypto/sha256"
	"fmt"
	"os"
	"path/filepath"
	"testing"
)

// Contra servidores de verdad: los monta tests/emulador/servidores.sh.
func TestServers(t *testing.T) {
	if os.Getenv("SERVIDORES") == "" {
		t.Skip("sin servidores")
	}
	dir := t.TempDir()
	if err := Start(filepath.Join(dir, "servidores.conf"), "clave-de-prueba", dir); err != nil {
		t.Fatal(err)
	}
	for _, s := range []struct {
		name, kind, base, disk string
		opt                    map[string]any
	}{
		{"red-smb", "smb", "pruebas/", "/srv/smb", map[string]any{"port": "445", "domain": "WORKGROUP"}},
		{"red-ftps", "ftp", "", "/srv/ftp", map[string]any{"port": "21", "explicit_tls": "true", "no_check_certificate": "true"}},
		{"red-ftp", "ftp", "", "/srv/ftp2", map[string]any{"port": "2121"}},
	} {
		t.Run(s.name, func(t *testing.T) {
			s.opt["host"], s.opt["user"], s.opt["pass"] = "127.0.0.1", "prueba", "clave 1"
			call(t, "config/create", map[string]any{"name": s.name, "type": s.kind, "parameters": s.opt,
				"opt": map[string]any{"nonInteractive": true, "obscure": true}})
			fs := s.name + ":" + s.base
			upload := func(text, to string) {
				local := filepath.Join(dir, "envío")
				if err := os.WriteFile(local, []byte(text), 0o600); err != nil {
					t.Fatal(err)
				}
				call(t, "operations/copyfile", map[string]any{"srcFs": dir, "srcRemote": "envío", "dstFs": fs, "dstRemote": to,
					"_config": map[string]any{"IgnoreTimes": true, "IgnoreSize": true, "IgnoreChecksum": true, "Inplace": true}, "_group": "traspaso"})
				sum := call(t, "operations/hashsumfile", map[string]any{"fs": fs, "remote": to, "hashType": "sha256", "download": true})["hash"]
				if sum != fmt.Sprintf("%x", sha256.Sum256([]byte(text))) {
					t.Fatalf("huella distinta: %v", sum)
				}
			}
			want := func(name, text string) {
				t.Helper()
				if got, err := os.ReadFile(filepath.Join(s.disk, name)); err != nil || string(got) != text {
					t.Fatalf("%s: %q %v", name, got, err)
				}
			}
			call(t, "operations/mkdir", map[string]any{"fs": fs, "remote": "año ñ"})
			upload("uno", "año ñ/docfiles-parte-1")
			if err := Replace(fs, "año ñ/docfiles-parte-1", "año ñ/nota.md", false); err != nil {
				t.Fatal(err)
			}
			want("año ñ/nota.md", "uno")
			for i, text := range []string{"dos", "tres, más largo", ""} {
				temp := fmt.Sprintf("año ñ/docfiles-parte-%d", i+2)
				upload(text, temp)
				if err := Replace(fs, temp, "año ñ/nota.md", true); err != nil {
					t.Fatal(err)
				}
				want("año ñ/nota.md", text)
			}
			list, _ := os.ReadDir(filepath.Join(s.disk, "año ñ"))
			if len(list) != 1 {
				t.Fatalf("quedan restos: %v", list)
			}
			stat := func(p string) any {
				return call(t, "operations/stat", map[string]any{"fs": fs, "remote": p, "opt": map[string]any{"filesOnly": true}})["item"]
			}
			if stat("no está.md") != nil || stat("tampoco/no está.md") != nil || stat("año ñ/nota.md") == nil {
				t.Fatal("no distingue lo que existe")
			}
			call(t, "sync/move", map[string]any{"srcFs": fs + "año ñ", "dstFs": fs + "otra", "createEmptySrcDirs": true, "deleteEmptySrcDirs": true})
			want("otra/nota.md", "")
			call(t, "operations/mkdir", map[string]any{"fs": fs, "remote": "copia"})
			call(t, "sync/copy", map[string]any{"srcFs": fs + "otra", "dstFs": fs + "copia", "createEmptySrcDirs": true})
			want("copia/nota.md", "")
			call(t, "operations/movefile", map[string]any{"srcFs": fs, "srcRemote": "copia/nota.md", "dstFs": fs, "dstRemote": "copia/Nota.md"})
			want("copia/Nota.md", "")
			// rmdirs solo quita lo vacío.
			call(t, "operations/rmdirs", map[string]any{"fs": fs, "remote": "copia"})
			want("copia/Nota.md", "")
			call(t, "operations/deletefile", map[string]any{"fs": fs, "remote": "copia/Nota.md"})
			call(t, "operations/rmdirs", map[string]any{"fs": fs, "remote": "copia"})
			call(t, "operations/purge", map[string]any{"fs": fs, "remote": "otra"})
			if list, _ := os.ReadDir(s.disk); len(list) != 0 {
				t.Fatalf("quedan restos: %v", list)
			}
		})
	}
}
