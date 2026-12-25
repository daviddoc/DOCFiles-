package bridge

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"fmt"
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

	// Huella que se compara con la de OneDrive.
	stat := func(remote string) map[string]any {
		item, _ := call(t, "operations/stat", map[string]any{
			"fs": dst, "remote": remote,
			"opt": map[string]any{"filesOnly": true, "showHash": true, "hashTypes": []string{"quickxor"}},
		})["item"].(map[string]any)
		return item
	}
	if stat("no existe.txt") != nil {
		t.Fatal("un archivo que no existe debe devolver null")
	}
	before := stat("año.txt")["Hashes"].(map[string]any)["quickxor"]
	if before == nil || before == "" {
		t.Fatal("falta la huella quickxor")
	}

	// Mismo tamaño y misma fecha: con IgnoreTimes se escribe igualmente.
	info, err := os.Stat(filepath.Join(dst, "año.txt"))
	if err != nil {
		t.Fatal(err)
	}
	changed := bytes.Replace(want, []byte("c"), []byte("C"), 1)
	if err := os.WriteFile(filepath.Join(src, "año.txt"), changed, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(filepath.Join(src, "año.txt"), info.ModTime(), info.ModTime()); err != nil {
		t.Fatal(err)
	}
	call(t, "operations/copyfile", map[string]any{
		"srcFs": src, "srcRemote": "año.txt", "dstFs": dst, "dstRemote": "año.txt",
		"_config": map[string]any{"IgnoreTimes": true},
	})
	if got, _ = os.ReadFile(filepath.Join(dst, "año.txt")); !bytes.Equal(got, changed) {
		t.Fatal("la escritura forzada no se ha hecho")
	}
	if stat("año.txt")["Hashes"].(map[string]any)["quickxor"] == before {
		t.Fatal("la huella no ha cambiado")
	}

	// Copiar y mover carpetas enteras, con las vacías incluidas.
	if err := os.MkdirAll(filepath.Join(dir, "c", "vacía"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "c", "x.txt"), want, 0o600); err != nil {
		t.Fatal(err)
	}
	folders := func(from, to string) map[string]any {
		return map[string]any{
			"srcFs": filepath.Join(dir, from), "dstFs": filepath.Join(dir, to),
			"createEmptySrcDirs": true, "deleteEmptySrcDirs": true,
		}
	}
	call(t, "sync/copy", folders("c", "d"))
	call(t, "sync/move", folders("c", "e"))
	for _, p := range []string{"d/vacía", "d/x.txt", "e/vacía", "e/x.txt"} {
		if _, err := os.Stat(filepath.Join(dir, p)); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := os.Stat(filepath.Join(dir, "c")); !os.IsNotExist(err) {
		t.Fatal("la carpeta movida sigue en su sitio")
	}

	// Sustituir un archivo por otro ya comprobado.
	put := func(name, text string) {
		if err := os.WriteFile(filepath.Join(dst, name), []byte(text), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	put("temporal", "nuevo")
	put("final.txt", "viejo")
	if Replace(dst, "temporal", "final.txt", false) == nil {
		t.Fatal("no debe pisar un archivo sin permiso")
	}
	if err := Replace(dst, "temporal", "final.txt", true); err != nil {
		t.Fatal(err)
	}
	if got, _ = os.ReadFile(filepath.Join(dst, "final.txt")); string(got) != "nuevo" {
		t.Fatalf("no se ha sustituido: %q", got)
	}
	sum := call(t, "operations/hashsumfile", map[string]any{"fs": dst, "remote": "final.txt", "hashType": "sha256", "download": true})["hash"]
	if want := fmt.Sprintf("%x", sha256.Sum256([]byte("nuevo"))); sum != want {
		t.Fatalf("huella %v, se esperaba %s", sum, want)
	}

	// Las huellas que comparan OneDrive, Google Drive y kDrive.
	for _, kind := range []string{"quickxor", "md5", "xxh3"} {
		item := call(t, "operations/stat", map[string]any{"fs": dst, "remote": "final.txt",
			"opt": map[string]any{"filesOnly": true, "showHash": true, "hashTypes": []string{kind}}})["item"].(map[string]any)
		h, _ := item["Hashes"].(map[string]any)[kind].(string)
		read := call(t, "operations/hashsumfile", map[string]any{"fs": dst, "remote": "final.txt", "hashType": kind, "download": true})["hash"]
		if h == "" || h != read {
			t.Fatalf("huella %s: %q y %q", kind, h, read)
		}
	}

	// Lo que contesta la app al asistente de cada nube, hasta que toca abrir el navegador.
	for kind, name := range map[string]string{"drive": "config_shared_client_id"} {
		out := call(t, "config/create", map[string]any{"name": "nube-" + kind, "type": kind,
			"parameters": map[string]any{"config_is_local": "true"}, "opt": map[string]any{"nonInteractive": true}})
		option, _ := out["Option"].(map[string]any)
		if option["Name"] != name {
			t.Fatalf("%s pregunta %v", kind, option["Name"])
		}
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
	for _, m := range []string{"config/oauthstatus", "config/oauthstop", "operations/mkdir", "operations/stat", "operations/purge",
		"operations/movefile", "operations/deletefile", "sync/copy", "sync/move", "core/stats", "core/version", "operations/hashsumfile", "operations/rmdirs", "job/stopgroup", "config/get"} {
		if r := Call(m, "{}"); r.Status == 404 {
			t.Fatalf("falta la orden %s", m)
		}
	}
}
