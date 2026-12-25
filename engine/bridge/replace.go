package bridge

import (
	"context"
	"errors"
	"path"

	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/cache"
)

// Previous es el principio del nombre que toma un archivo mientras se sustituye
// en los servidores que no dejan cambiar el nombre a otro que ya existe.
const Previous = "docfiles-anterior-"

// Replace pone temp, que ya está subido y comprobado, en el sitio de dest.
//
// No usa operations/movefile porque Rclone borra antes el destino: un corte en ese
// momento dejaría el servidor sin el archivo. Aquí siempre queda una versión entera.
func Replace(fsPath, temp, dest string, overwrite bool) error {
	ctx := context.Background()
	f, err := cache.Get(ctx, fsPath)
	if err != nil {
		return err
	}
	move := f.Features().Move
	if move == nil {
		return errors.New("el servidor no permite cambiar nombres")
	}
	src, err := f.NewObject(ctx, temp)
	if err != nil {
		return err
	}
	old, err := f.NewObject(ctx, dest)
	switch {
	case errors.Is(err, fs.ErrorObjectNotFound):
		old = nil
	case err != nil:
		return err
	case !overwrite:
		return errors.New("ya existe un archivo con ese nombre")
	}
	rename := func(o fs.Object, to string) error {
		from := o.Remote()
		_, err := move(ctx, o, to)
		if err == nil {
			return nil
		}
		// El cambio pudo hacerse y fallar la consulta de después.
		if _, gone := f.NewObject(ctx, from); errors.Is(gone, fs.ErrorObjectNotFound) {
			if _, there := f.NewObject(ctx, to); there == nil {
				return nil
			}
		}
		return err
	}
	err = rename(src, dest)
	if err == nil || old == nil {
		return err
	}

	backup := PreviousName(dest)
	if stale, e := f.NewObject(ctx, backup); e == nil {
		if e = stale.Remove(ctx); e != nil {
			return err
		}
	}
	if e := rename(old, backup); e != nil {
		return err
	}
	if e := rename(src, dest); e != nil {
		if o, found := f.NewObject(ctx, backup); found == nil {
			_ = rename(o, dest)
		}
		return e
	}
	if o, e := f.NewObject(ctx, backup); e == nil {
		_ = o.Remove(ctx)
	}
	return nil
}

// PreviousName es el nombre provisional de dest. Si hay un corte a mitad, permite recuperarlo.
func PreviousName(dest string) string {
	dir, base := path.Split(dest)
	return dir + Previous + base
}
