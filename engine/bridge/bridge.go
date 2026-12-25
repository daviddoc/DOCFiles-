// Package bridge conecta DOCFiles+ con Rclone.
//
// Solo incluye los servicios previstos: almacenamiento local, OneDrive, Google Drive, kDrive, SMB y FTP.
package bridge

import (
	"context"
	"errors"
	"fmt"
	"os"
	"sync"
	"time"

	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/accounting"
	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/fs/config/configfile"
	"github.com/rclone/rclone/lib/oauthutil"
	"github.com/rclone/rclone/librclone/librclone"

	_ "github.com/rclone/rclone/backend/drive"
	_ "github.com/rclone/rclone/backend/ftp"
	_ "github.com/rclone/rclone/backend/kdrive"
	_ "github.com/rclone/rclone/backend/local"
	_ "github.com/rclone/rclone/backend/onedrive"
	_ "github.com/rclone/rclone/backend/smb"
	_ "github.com/rclone/rclone/fs/operations" // registra operations/*
	_ "github.com/rclone/rclone/fs/sync"       // registra sync/*
)

var (
	mu    sync.Mutex
	ready bool
)

// Result es la respuesta de una llamada. Status 200 significa correcto.
type Result struct {
	Output string
	Status int
}

// Start prepara el motor. La configuración se guarda cifrada con password.
func Start(configPath, password, cacheDir string) error {
	mu.Lock()
	defer mu.Unlock()
	if ready {
		return nil
	}
	if configPath == "" || password == "" || cacheDir == "" {
		return errors.New("faltan datos para iniciar el motor")
	}
	for _, name := range []string{"HOME", "TMPDIR", "XDG_CACHE_HOME", "XDG_CONFIG_HOME"} {
		if err := os.Setenv(name, cacheDir); err != nil {
			return err
		}
	}

	ctx := context.Background()
	fs.GetConfig(ctx).AskPassword = false
	// Un servidor apagado no debe tener esperando a la persona.
	fs.GetConfig(ctx).ConnectTimeout = fs.Duration(15 * time.Second)

	if err := config.SetConfigPath(configPath); err != nil {
		return err
	}
	if err := config.SetConfigPassword(password); err != nil {
		return err
	}
	// Rclone termina el proceso si no puede leer la configuración.
	// Se comprueba antes para poder mostrar el error en pantalla.
	if err := checkConfig(configPath); err != nil {
		return fmt.Errorf("no se puede leer la configuración guardada: %w", err)
	}
	configfile.Install()

	// El navegador lo abre Android con la dirección de config/oauthstatus.
	oauthutil.OpenURL = func(string) error { return nil }

	accounting.Start(ctx)
	ready = true
	return nil
}

func checkConfig(path string) error {
	f, err := os.Open(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	defer func() { _ = f.Close() }()
	_, err = config.Decrypt(f)
	return err
}

// Call ejecuta una orden de Rclone con entrada y salida en JSON.
func Call(method, input string) *Result {
	mu.Lock()
	ok := ready
	mu.Unlock()
	if !ok {
		return &Result{Output: `{"error":"el motor no está iniciado"}`, Status: 503}
	}
	output, status := librclone.RPC(method, input)
	return &Result{Output: output, Status: status}
}
