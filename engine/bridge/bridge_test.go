package bridge

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
)

func call(t *testing.T, method string, in map[string]any) map[string]any {
	t.Helper()
	raw, err := json.Marshal(in)
	if err != nil {
		t.Fatal(err)
	}
	r := Call(method, string(raw))
	if r.Status != 200 {
		t.Fatalf("%s: %d %s", method, r.Status, r.Output)
	}
	out := map[string]any{}
	if err := json.Unmarshal([]byte(r.Output), &out); err != nil {
		t.Fatal(err)
	}
	return out
}

func TestEngine(t *testing.T) {
	dir := t.TempDir()
	conf := filepath.Join(dir, "motor.conf")
	if r := Call("rc/noop", "{}"); r.Status == 200 {
		t.Fatal("no debería responder antes de iniciarse")
	}
	if err := Start(conf, "clave-de-prueba", dir); err != nil {
		t.Fatal(err)
	}

	// Copia entre carpetas, como en la descarga y la subida.
	src, dst := filepath.Join(dir, "a"), filepath.Join(dir, "b")
	if err := os.Mkdir(src, 0o700); err != nil {
		t.Fatal(err)
	}
	want := []byte("contenido ñ €")
	if err := os.WriteFile(filepath.Join(src, "año.txt"), want, 0o600); err != nil {
		t.Fatal(err)
	}
	call(t, "operations/copyfile", map[string]any{
		"srcFs": src, "srcRemote": "año.txt", "dstFs": dst, "dstRemote": "año.txt",
	})
	got, err := os.ReadFile(filepath.Join(dst, "año.txt"))
	if err != nil || !bytes.Equal(got, want) {
		t.Fatalf("copia distinta: %q %v", got, err)
	}
	if n := len(call(t, "operations/list", map[string]any{"fs": dst, "remote": ""})["list"].([]any)); n != 1 {
		t.Fatalf("se esperaba 1 archivo, hay %d", n)
	}

	// La configuración debe quedar cifrada.
	call(t, "config/create", map[string]any{
		"name": "secreto", "type": "ftp",
		"parameters": map[string]any{"host": "servidor.example"},
		"opt":        map[string]any{"nonInteractive": true},
	})
	raw, err := os.ReadFile(conf)
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Contains(raw, []byte("servidor.example")) || !bytes.Contains(raw, []byte("RCLONE_ENCRYPT_V0:")) {
		t.Fatal("la configuración no está cifrada")
	}
	for _, m := range []string{"config/oauthstatus", "config/oauthstop", "operations/mkdir", "operations/stat", "core/version"} {
		if r := Call(m, "{}"); r.Status == 404 {
			t.Fatalf("falta la orden %s", m)
		}
	}
}
