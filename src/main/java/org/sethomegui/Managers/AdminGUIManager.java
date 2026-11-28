package org.sethomegui.Managers;

import dev.dejvokep.boostedyaml.YamlDocument;
import dev.dejvokep.boostedyaml.block.implementation.Section;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.sethomegui.SetHomeGUI;
import org.sethomegui.Storage.PlayerSummary;
import org.sethomegui.Utils.Utils;

import java.io.File;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public class AdminGUIManager {

    private final SetHomeGUI plugin;
    private final Map<UUID, Integer> adminPage = new HashMap<>();
    private final Map<UUID, String> searchFilters = new HashMap<>();

    // Instantánea inmutable y ya ordenada. Se reemplaza entera de una vez, así leerla desde
    // el hilo principal no copia nada ni necesita sincronización, por grande que sea.
    private volatile List<PlayerSummary> cachedPlayers = Collections.emptyList();

    // Índice por UUID para poder actualizar un solo jugador sin recorrer ni copiar la lista.
    private final Map<UUID, PlayerSummary> playerIndex = new ConcurrentHashMap<>();

    // Evita que varias creaciones de home simultáneas lancen recargas completas solapadas.
    private final AtomicBoolean reloadInProgress = new AtomicBoolean(false);

    public final NamespacedKey actionKey;
    public final NamespacedKey targetUuidKey;
    public final NamespacedKey targetHomeKey;

    public AdminGUIManager(SetHomeGUI plugin) {
        this.plugin = plugin;
        this.actionKey = new NamespacedKey(plugin, "adm_action");
        this.targetUuidKey = new NamespacedKey(plugin, "adm_target_uuid");
        this.targetHomeKey = new NamespacedKey(plugin, "adm_target_home");
    }

    /**
     * Carga asíncronamente todos los datos de los hogares en la memoria RAM.
     * Recuerda llamarlo en el onEnable() de tu clase principal (SetHomeGUI.java).
     */
    public void loadPlayersCacheAsync() {
        // Si ya hay una recarga en curso no encolamos otra: con muchos jugadores creando
        // homes a la vez, esto por sí solo multiplicaba el trabajo por cada evento.
        if (!reloadInProgress.compareAndSet(false, true)) return;

        Bukkit.getAsyncScheduler().runNow(plugin, (task) -> {
            long startTime = System.currentTimeMillis();
            try {
                // El backend devuelve uuid + nombre + número de hogares en UNA sola operación.
                // Antes se construía un OfflinePlayer por jugador y se le pedía getName(), lo que
                // consultaba la caché de perfiles del servidor y, si fallaba, la API de Mojang por HTTP.
                List<PlayerSummary> summaries = new ArrayList<>(plugin.getStorageManager().listPlayerSummaries());

                // Ordenamos por el nombre ya resuelto. El comparador anterior llamaba a getName()
                // en cada comparación, es decir O(n log n) resoluciones de perfil en lugar de ninguna.
                summaries.sort(Comparator.comparing(PlayerSummary::getSearchName));

                Map<UUID, PlayerSummary> index = new HashMap<>(Math.max(16, summaries.size() * 2));
                for (PlayerSummary summary : summaries) {
                    index.put(summary.getUuid(), summary);
                }

                playerIndex.clear();
                playerIndex.putAll(index);
                cachedPlayers = Collections.unmodifiableList(summaries);

                plugin.getLogger().info("Loaded " + summaries.size() + " admin records into memory cache ("
                        + (System.currentTimeMillis() - startTime) + "ms).");
            } finally {
                reloadInProgress.set(false);
            }
        });
    }

    /**
     * Reconstruye la lista ordenada a partir del índice. Solo se usa en actualizaciones
     * puntuales de un jugador, nunca en el camino crítico de abrir el menú.
     */
    private void rebuildSortedSnapshot() {
        List<PlayerSummary> sorted = new ArrayList<>(playerIndex.values());
        sorted.sort(Comparator.comparing(PlayerSummary::getSearchName));
        cachedPlayers = Collections.unmodifiableList(sorted);
    }

    /**
     * Registra dinámicamente un jugador en la caché en caliente (Por ejemplo, al crear su primer home).
     */
    public void registerPlayerInCache(OfflinePlayer player) {
        UUID uuid = player.getUniqueId();
        int homeCount = plugin.getHomeManager().getHomeCount(uuid);

        PlayerSummary existing = playerIndex.get(uuid);
        if (existing != null) {
            // Ya estaba: solo cambia su recuento, la lista ordenada no se toca.
            playerIndex.put(uuid, existing.withHomeCount(homeCount));
            refreshSnapshotEntry(uuid);
            return;
        }

        // Jugador nuevo en el panel. Su nombre lo tenemos aquí sin coste porque está conectado.
        playerIndex.put(uuid, new PlayerSummary(uuid, player.getName(), homeCount));
        Bukkit.getAsyncScheduler().runNow(plugin, (task) -> rebuildSortedSnapshot());
    }

    /**
     * Sustituye un único elemento de la instantánea sin reordenar ni recargar nada.
     */
    private void refreshSnapshotEntry(UUID uuid) {
        PlayerSummary updated = playerIndex.get(uuid);
        if (updated == null) return;

        List<PlayerSummary> current = cachedPlayers;
        List<PlayerSummary> copy = new ArrayList<>(current);
        for (int i = 0; i < copy.size(); i++) {
            if (copy.get(i).getUuid().equals(uuid)) {
                copy.set(i, updated);
                cachedPlayers = Collections.unmodifiableList(copy);
                return;
            }
        }
    }

    /**
     * Remueve un jugador de la caché en memoria si ya no tiene hogares guardados.
     */
    public void removePlayerFromCacheIfEmpty(OfflinePlayer player) {
        UUID uuid = player.getUniqueId();
        int remaining = plugin.getHomeManager().getHomeCount(uuid);

        if (remaining <= 0) {
            if (playerIndex.remove(uuid) != null) {
                Bukkit.getAsyncScheduler().runNow(plugin, (task) -> rebuildSortedSnapshot());
            }
            return;
        }

        PlayerSummary existing = playerIndex.get(uuid);
        if (existing != null) {
            playerIndex.put(uuid, existing.withHomeCount(remaining));
            refreshSnapshotEntry(uuid);
        }
    }

    public void openAdminMenu(Player player) {
        UUID uuid = player.getUniqueId();
        YamlDocument config = plugin.getGuisConfig();
        Section section = config.getSection("gui.admin-gui");
        if (section == null) return;

        String unknownNameConfig = section.getString("unknown-player-name", "&7Unknown");
        int currentPage = adminPage.getOrDefault(uuid, 1);
        String filter = searchFilters.getOrDefault(uuid, "").toLowerCase();

        // Leemos la instantánea inmutable. Sin filtro no copiamos nada en absoluto,
        // por muchos miles de jugadores que haya registrados.
        List<PlayerSummary> snapshot = cachedPlayers;
        List<PlayerSummary> filteredPlayers;

        if (filter.isEmpty()) {
            filteredPlayers = snapshot;
        } else {
            filteredPlayers = new ArrayList<>();
            for (PlayerSummary summary : snapshot) {
                if (summary.getSearchName().contains(filter)) {
                    filteredPlayers.add(summary);
                }
            }
        }

        List<Integer> slots = section.getIntList("slots");
        int itemsPerPage = slots.size();
        if (itemsPerPage == 0) return;

        int maxPages = (int) Math.ceil((double) filteredPlayers.size() / itemsPerPage);
        if (maxPages == 0) maxPages = 1;

        if (currentPage > maxPages) {
            currentPage = maxPages;
            adminPage.put(uuid, currentPage);
        }

        String titleStr = section.getString("title", "Admin Menu")
                .replace("%page%", String.valueOf(currentPage))
                .replace("%max_page%", String.valueOf(maxPages));

        int size = section.getInt("size", 54);

        Inventory gui;
        if (player.getOpenInventory().getTopInventory().getHolder() instanceof AdminMainHolder &&
                player.getOpenInventory().getTopInventory().getSize() == size) {
            gui = player.getOpenInventory().getTopInventory();
            gui.clear();
        } else {
            gui = Bukkit.createInventory(new AdminMainHolder(), size, Utils.color(titleStr));
        }

        Section itemsSec = section.getSection("items");
        if (itemsSec != null) {
            for (Object keyObj : itemsSec.getKeys()) {
                String key = String.valueOf(keyObj);
                if (key.equalsIgnoreCase("player-head")) continue;
                Section itemData = itemsSec.getSection(key);
                if (itemData == null) continue;

                ItemStack item;
                if (itemData.contains("value")) {
                    item = Utils.getHeadFromBase64(itemData.getString("value"));
                } else {
                    Material mat = Material.matchMaterial(itemData.getString("type", "STONE"));
                    item = new ItemStack(mat != null ? mat : Material.STONE);
                }

                ItemMeta meta = item.getItemMeta();
                if (meta != null) {
                    meta.setDisplayName(Utils.color(itemData.getString("display-name", "")));
                    if (itemData.contains("lore")) {
                        List<String> lore = new ArrayList<>();
                        for (String line : itemData.getStringList("lore")) lore.add(Utils.color(line));
                        meta.setLore(lore);
                    }

                    if (key.equalsIgnoreCase("search-button")) {
                        meta.getPersistentDataContainer().set(actionKey, PersistentDataType.STRING, "search");
                    } else if (key.equalsIgnoreCase("previous-page")) {
                        meta.getPersistentDataContainer().set(actionKey, PersistentDataType.STRING, "prev_page");
                    } else if (key.equalsIgnoreCase("next-page")) {
                        meta.getPersistentDataContainer().set(actionKey, PersistentDataType.STRING, "next_page");
                    }
                    item.setItemMeta(meta);
                }

                if (itemData.contains("slots")) {
                    for (int s : itemData.getIntList("slots")) gui.setItem(s, item);
                } else if (itemData.contains("slot")) {
                    gui.setItem(itemData.getInt("slot"), item);
                }
            }
        }

        Section headTemplate = section.getSection("items.player-head");
        if (headTemplate != null && !filteredPlayers.isEmpty()) {
            int startIndex = (currentPage - 1) * itemsPerPage;
            for (int i = 0; i < itemsPerPage; i++) {
                int globalIndex = startIndex + i;
                if (globalIndex >= filteredPlayers.size()) break;

                PlayerSummary target = filteredPlayers.get(globalIndex);
                int headSlot = slots.get(i);

                // El nombre viene de nuestros datos, así que la cabeza se construye sin
                // tocar el perfil del jugador ni su archivo en disco.
                ItemStack head = Utils.getPlayerHead(target.getUuid(), target.getName());
                ItemMeta meta = head.getItemMeta();
                if (meta != null) {
                    String pName = target.getName() != null ? target.getName() : Utils.color(unknownNameConfig);
                    meta.setDisplayName(Utils.color(headTemplate.getString("display-name", "").replace("%player_name%", pName)));

                    // El recuento ya viene en la ficha: cero consultas al backend al pintar.
                    int totalHomes = target.getHomeCount();

                    List<String> lore = new ArrayList<>();
                    for (String line : headTemplate.getStringList("lore")) {
                        lore.add(Utils.color(line
                                .replace("%player_uuid%", target.getUuid().toString())
                                .replace("%current_homes%", String.valueOf(totalHomes))));
                    }
                    meta.setLore(lore);

                    meta.getPersistentDataContainer().set(actionKey, PersistentDataType.STRING, "open_player");
                    meta.getPersistentDataContainer().set(targetUuidKey, PersistentDataType.STRING, target.getUuid().toString());

                    head.setItemMeta(meta);
                }
                gui.setItem(headSlot, head);
            }
        }

        if (player.getOpenInventory().getTopInventory() != gui) {
            player.openInventory(gui);
        }
    }

    public void openAdminPlayerHomesMenu(Player admin, UUID targetUuid, int page) {
        Section section = plugin.getGuisConfig().getSection("gui.admin-gui.admin-player-homes-gui");
        if (section == null) return;

        // La lectura del backend se hace fuera del hilo del servidor: con MySQL y un jugador
        // desconectado que aun no este en cache, hacerlo en linea congelaria la partida.
        Bukkit.getAsyncScheduler().runNow(plugin, (loadTask) -> {
            YamlDocument loaded = plugin.getHomeManager().getPlayerFile(targetUuid);

            if (loaded == null || loaded.getStringList("homes").isEmpty()) {
                String noHomesMsg = plugin.getMainConfig().getString(
                        "messages.admin.no-homes-found",
                        "&cThis player does not have any homes configurations."
                );
                admin.sendMessage(Utils.color(noHomesMsg));
                return;
            }

            renderAdminPlayerHomesMenu(admin, targetUuid, page, section, loaded);
        });
    }

    /**
     * Pinta el menu una vez los datos ya estan en memoria.
     */
    private void renderAdminPlayerHomesMenu(Player admin, UUID targetUuid, int page,
                                            Section section, YamlDocument targetData) {
        admin.getScheduler().run(plugin, (task) -> {
            try {
                List<String> homeNames = targetData.getStringList("homes");
                if (homeNames == null) homeNames = new ArrayList<>();

                List<Integer> slots = section.getIntList("home-slots");
                int itemsPerPage = slots.size();
                if (itemsPerPage == 0) return;

                int maxPage = (int) Math.ceil((double) homeNames.size() / itemsPerPage);
                if (maxPage == 0) maxPage = 1;
                final int currentPage = Math.min(page, maxPage);
                setPage(admin.getUniqueId(), currentPage);

                String targetName = Bukkit.getOfflinePlayer(targetUuid).getName();
                if (targetName == null) targetName = "Unknown";

                String titleStr = section.getString("title", "&8Homes of %player%")
                        .replace("%player%", targetName)
                        .replace("%page%", String.valueOf(currentPage))
                        .replace("%max_page%", String.valueOf(maxPage));

                int size = section.getInt("size", 54);

                Inventory gui;
                if (admin.getOpenInventory().getTopInventory().getHolder() instanceof AdminHomesHolder &&
                        admin.getOpenInventory().getTopInventory().getSize() == size) {
                    gui = admin.getOpenInventory().getTopInventory();
                    gui.clear();
                } else {
                    gui = Bukkit.createInventory(new AdminHomesHolder(targetUuid), size, Utils.color(titleStr));
                }

                Section itemsSec = section.getSection("items");
                if (itemsSec != null) {
                    for (Object itemKey : itemsSec.getKeys()) {
                        String id = String.valueOf(itemKey);
                        if (id.equals("home-item")) continue;

                        Section itemSec = section.getSection("items." + id);
                        if (itemSec == null) continue;

                        ItemStack item;
                        if (itemSec.contains("value")) {
                            item = Utils.getHeadFromBase64(itemSec.getString("value"));
                        } else {
                            Material mat = Material.matchMaterial(itemSec.getString("type", "BARRIER"));
                            item = new ItemStack(mat != null ? mat : Material.BARRIER);
                        }

                        ItemMeta meta = item.getItemMeta();
                        if (meta != null) {
                            meta.setDisplayName(Utils.color(itemSec.getString("display-name", "")));
                            List<String> lore = new ArrayList<>();
                            for (String line : itemSec.getStringList("lore")) lore.add(Utils.color(line));
                            meta.setLore(lore);

                            if (id.equalsIgnoreCase("back")) {
                                meta.getPersistentDataContainer().set(actionKey, PersistentDataType.STRING, "go_back");
                            } else if (id.equalsIgnoreCase("previous-page")) {
                                meta.getPersistentDataContainer().set(actionKey, PersistentDataType.STRING, "homes_prev");
                            } else if (id.equalsIgnoreCase("next-page")) {
                                meta.getPersistentDataContainer().set(actionKey, PersistentDataType.STRING, "homes_next");
                            }
                            item.setItemMeta(meta);
                        }

                        if (itemSec.contains("slot")) {
                            gui.setItem(itemSec.getInt("slot"), item);
                        } else if (itemSec.contains("slots")) {
                            for (int s : itemSec.getIntList("slots")) gui.setItem(s, item);
                        }
                    }
                }

                Section homeTemplate = section.getSection("items.home-item");
                if (homeTemplate != null && !homeNames.isEmpty()) {
                    int startIndex = (currentPage - 1) * itemsPerPage;
                    for (int i = 0; i < itemsPerPage; i++) {
                        int globalIndex = startIndex + i;
                        if (globalIndex >= homeNames.size()) break;

                        String homeName = homeNames.get(globalIndex);
                        Section homeData = targetData.getSection(homeName);
                        if (homeData == null) continue;

                        Material mat = Material.matchMaterial(homeTemplate.getString("type", "CYAN_BED"));
                        ItemStack homeItem = new ItemStack(mat != null ? mat : Material.CYAN_BED);
                        ItemMeta meta = homeItem.getItemMeta();

                        if (meta != null) {
                            meta.setDisplayName(Utils.color(homeTemplate.getString("display-name", "").replace("%home_name%", homeName)));
                            List<String> lore = new ArrayList<>();
                            for (String line : homeTemplate.getStringList("lore")) {
                                String formatted = line
                                        .replace("%home_world%", homeData.getString("world", "world"))
                                        .replace("%home_x%", String.format(java.util.Locale.US, "%.1f", homeData.getDouble("x", 0.0)))
                                        .replace("%home_y%", String.format(java.util.Locale.US, "%.1f", homeData.getDouble("y", 0.0)))
                                        .replace("%home_z%", String.format(java.util.Locale.US, "%.1f", homeData.getDouble("z", 0.0)));
                                lore.add(Utils.color(formatted));
                            }
                            meta.setLore(lore);

                            meta.getPersistentDataContainer().set(actionKey, PersistentDataType.STRING, "interact_home");
                            meta.getPersistentDataContainer().set(targetUuidKey, PersistentDataType.STRING, targetUuid.toString());
                            meta.getPersistentDataContainer().set(targetHomeKey, PersistentDataType.STRING, homeName);

                            homeItem.setItemMeta(meta);
                        }
                        gui.setItem(slots.get(i), homeItem);
                    }
                }

                if (admin.getOpenInventory().getTopInventory() != gui) {
                    admin.openInventory(gui);
                }
            } catch (Exception e) {
                String recordErrorMsg = plugin.getMainConfig().getString(
                        "messages.admin.player-record-error",
                        "&cError processing player record."
                );
                admin.sendMessage(Utils.color(recordErrorMsg));
                e.printStackTrace();
            }
        }, null);
    }

    public void openAdminConfirmationMenu(Player admin, UUID targetUuid, String homeName) {
        Section section = plugin.getGuisConfig().getSection("gui.admin-gui.admin-confirmation-gui");
        if (section == null) return;

        admin.getScheduler().run(plugin, (task) -> {
            String titleStr = section.getString("title", "Confirm").replace("%home_name%", homeName);
            int size = section.getInt("size", 27);

            Inventory gui;
            if (admin.getOpenInventory().getTopInventory().getHolder() instanceof AdminConfirmHolder &&
                    admin.getOpenInventory().getTopInventory().getSize() == size) {
                gui = admin.getOpenInventory().getTopInventory();
                gui.clear();
            } else {
                gui = Bukkit.createInventory(new AdminConfirmHolder(targetUuid, homeName), size, Utils.color(titleStr));
            }

            Section itemsSec = section.getSection("items");
            if (itemsSec != null) {
                for (Object itemKey : itemsSec.getKeys()) {
                    String id = String.valueOf(itemKey);
                    Section itemSec = section.getSection("items." + id);
                    if (itemSec == null) continue;

                    Material mat = Material.matchMaterial(itemSec.getString("type", "BARRIER"));
                    ItemStack item = new ItemStack(mat != null ? mat : Material.BARRIER);
                    ItemMeta meta = item.getItemMeta();

                    if (meta != null) {
                        meta.setDisplayName(Utils.color(itemSec.getString("display-name", "").replace("%home_name%", homeName)));
                        List<String> lore = new ArrayList<>();
                        for (String line : itemSec.getStringList("lore")) {
                            lore.add(Utils.color(line.replace("%home_name%", homeName)));
                        }
                        meta.setLore(lore);

                        if (id.equalsIgnoreCase("confirm-button")) {
                            meta.getPersistentDataContainer().set(actionKey, PersistentDataType.STRING, "confirm_wipe");
                        } else if (id.equalsIgnoreCase("cancel-button")) {
                            meta.getPersistentDataContainer().set(actionKey, PersistentDataType.STRING, "cancel_wipe");
                        }
                        item.setItemMeta(meta);
                    }

                    if (itemSec.contains("slot")) {
                        gui.setItem(itemSec.getInt("slot"), item);
                    } else if (itemSec.contains("slots")) {
                        for (int s : itemSec.getIntList("slots")) gui.setItem(s, item);
                    }
                }
            }

            if (admin.getOpenInventory().getTopInventory() != gui) {
                admin.openInventory(gui);
            }
        }, null);
    }

    public void openSearchChat(Player player) {
        player.closeInventory();
        List<String> promptLines = plugin.getConfig().getStringList("messages.admin.search-prompt");
        for (String line : promptLines) {
            player.sendMessage(Utils.color(line));
        }
        player.setMetadata("admin_search_mode", new org.bukkit.metadata.FixedMetadataValue(plugin, true));
    }

    public int getPage(UUID uuid) { return adminPage.getOrDefault(uuid, 1); }
    public void setPage(UUID uuid, int page) { adminPage.put(uuid, page); }
    public void setSearchFilter(UUID uuid, String filter) { searchFilters.put(uuid, filter); }
}