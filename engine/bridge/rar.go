package bridge

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"

	"github.com/nwaples/rardecode/v2"
)

// RarPassword es el error de un RAR que pide contraseña o al que se le ha dado otra.
const RarPassword = "RAR_PASSWORD"

var (
	rarBytes  atomic.Int64
	rarCancel atomic.Bool
)

// RarProgress devuelve los bytes ya extraídos.
func RarProgress() int64 { return rarBytes.Load() }

// CancelRar detiene la extracción en curso.
func CancelRar() { rarCancel.Store(true) }

// ListRar devuelve en JSON lo que hay en un RAR, sin extraerlo.
func ListRar(path, password string) (list string, err error) {
	defer func() {
		if p := recover(); p != nil {
			err = errors.New("el RAR está dañado")
		}
	}()
	var opts []rardecode.Option
	if password != "" {
		opts = append(opts, rardecode.Password(password))
	}
	files, err := rardecode.List(path, opts...)
	if err != nil {
		if password != "" {
			return "", errors.New(RarPassword)
		}
		return "", rarError(err)
	}
	type entry struct {
		Name     string
		Dir      bool
		Size     int64
		Modified int64
	}
	entries := make([]entry, 0, len(files))
	for _, f := range files {
		if (f.Encrypted || f.HeaderEncrypted) && password == "" {
			return "", errors.New(RarPassword)
		}
		if !f.IsDir && !f.Mode().IsRegular() {
			continue
		}
		e := entry{Name: f.Name, Dir: f.IsDir, Size: f.UnPackedSize}
		if !f.ModificationTime.IsZero() {
			e.Modified = f.ModificationTime.UnixMilli()
		}
		entries = append(entries, e)
	}
	out, err := json.Marshal(entries)
	return string(out), err
}

// RarSize devuelve lo que ocupará un RAR al extraerlo, o 0 si no se puede saber. Solo sirve para el porcentaje.
func RarSize(path, password string) (total int64) {
	defer func() {
		if p := recover(); p != nil {
			total = 0
		}
	}()
	// La cuenta anterior no es de este.
	rarBytes.Store(0)
	var opts []rardecode.Option
	if password != "" {
		opts = append(opts, rardecode.Password(password))
	}
	files, err := rardecode.List(path, opts...)
	if err != nil {
		return 0
	}
	for _, f := range files {
		if f.UnKnownSize || f.UnPackedSize < 0 {
			return 0
		}
		total += f.UnPackedSize
	}
	return total
}

// ExtractRar saca un RAR (también de la versión 5 y en varias partes) en una carpeta vacía.
func ExtractRar(path, password, dest string) (err error) {
	// Hay archivos dañados a propósito que hacen caer la biblioteca. Sin esto se cerraría la app.
	defer func() {
		if p := recover(); p != nil {
			err = errors.New("el RAR está dañado")
		}
	}()
	rarBytes.Store(0)
	rarCancel.Store(false)
	var opts []rardecode.Option
	if password != "" {
		opts = append(opts, rardecode.Password(password))
	}
	r, err := rardecode.OpenReader(path, opts...)
	if err != nil {
		return rarError(err)
	}
	defer func() { _ = r.Close() }()
	encrypted, files := false, 0
	for {
		h, err := r.Next()
		if errors.Is(err, io.EOF) {
			return nil
		}
		if err != nil {
			// Con los nombres cifrados, una contraseña equivocada da una lista sin sentido.
			if password != "" && files == 0 {
				return errors.New(RarPassword)
			}
			return rarError(err)
		}
		files++
		encrypted = encrypted || h.Encrypted || h.HeaderEncrypted
		target, err := rarTarget(dest, h.Name)
		if err != nil {
			return err
		}
		if h.IsDir {
			if err := os.MkdirAll(target, 0o700); err != nil {
				return err
			}
			continue
		}
		// Los enlaces podrían llevar fuera de la carpeta: no se crean.
		if !h.Mode().IsRegular() {
			continue
		}
		if err := rarFile(r, target); err != nil {
			// En los RAR antiguos, una contraseña equivocada solo se nota en los datos.
			if encrypted && !rarCancel.Load() && isRarError(err) {
				return errors.New(RarPassword)
			}
			return rarError(err)
		}
		if !h.ModificationTime.IsZero() {
			_ = os.Chtimes(target, h.ModificationTime, h.ModificationTime)
		}
	}
}

func rarFile(r io.Reader, target string) (err error) {
	if err := os.MkdirAll(filepath.Dir(target), 0o700); err != nil {
		return err
	}
	f, err := os.OpenFile(target, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	defer func() {
		if e := f.Close(); err == nil {
			err = e
		}
	}()
	_, err = io.Copy(rarWriter{f}, r)
	return err
}

type rarWriter struct{ f *os.File }

func (w rarWriter) Write(p []byte) (int, error) {
	if rarCancel.Load() {
		return 0, errors.New("cancelado")
	}
	n, err := w.f.Write(p)
	rarBytes.Add(int64(n))
	return n, err
}

func rarTarget(dest, name string) (string, error) {
	clean := strings.Map(func(c rune) rune {
		if c < ' ' || strings.ContainsRune(`:*?"<>|`, c) {
			return '_'
		}
		return c
	}, strings.ReplaceAll(name, `\`, "/"))
	if strings.HasPrefix(clean, "/") || !filepath.IsLocal(clean) {
		return "", fmt.Errorf("nombre peligroso dentro del archivo: %q", name)
	}
	return filepath.Join(dest, clean), nil
}

func isRarError(err error) bool { return strings.HasPrefix(err.Error(), "rardecode:") }

func rarError(err error) error {
	switch {
	case errors.Is(err, rardecode.ErrArchiveEncrypted), errors.Is(err, rardecode.ErrArchivedFileEncrypted),
		errors.Is(err, rardecode.ErrBadPassword):
		return errors.New(RarPassword)
	case errors.Is(err, os.ErrNotExist):
		return errors.New("falta una de las partes del RAR")
	case isRarError(err):
		return fmt.Errorf("el RAR está dañado o no se admite (%s)", strings.TrimPrefix(err.Error(), "rardecode: "))
	}
	return err
}
