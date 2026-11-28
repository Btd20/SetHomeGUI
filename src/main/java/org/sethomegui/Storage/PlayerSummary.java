package org.sethomegui.Storage;

import java.util.Locale;
import java.util.UUID;

/**
 * Ficha mínima de un jugador para el panel de administración.
 *
 * Sustituye a los objetos OfflinePlayer que se guardaban antes en caché: estos obligaban
 * a resolver el perfil del jugador (y, si no estaba en la caché del servidor, a consultar
 * la API de Mojang por HTTP) una vez por jugador, lo que hundía el rendimiento con miles
 * de registros. Aquí el nombre ya viene resuelto desde nuestro propio almacenamiento.
 */
public final class PlayerSummary {

    private final UUID uuid;
    private final String name;
    private final String searchName;
    private final int homeCount;

    public PlayerSummary(UUID uuid, String name, int homeCount) {
        this.uuid = uuid;
        this.name = name;
        // Precalculamos la versión en minúsculas: el buscador del panel la usa en cada tecla
        this.searchName = name == null ? "" : name.toLowerCase(Locale.ROOT);
        this.homeCount = homeCount;
    }

    public UUID getUuid() { return uuid; }

    /** Nombre guardado por el plugin, o null si ese jugador es anterior a esta versión. */
    public String getName() { return name; }

    /** Nombre en minúsculas, listo para filtrar sin crear basura en cada comparación. */
    public String getSearchName() { return searchName; }

    public int getHomeCount() { return homeCount; }

    public PlayerSummary withHomeCount(int newCount) {
        return new PlayerSummary(uuid, name, newCount);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof PlayerSummary)) return false;
        return uuid.equals(((PlayerSummary) other).uuid);
    }

    @Override
    public int hashCode() {
        return uuid.hashCode();
    }
}
