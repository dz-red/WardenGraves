package fun.wardensmp.graves;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Chest;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;

// Приватные могилы при смерти вместо дропа. keepInventory ВЫКЛ (плагин сам вырубает).
public class WardenGraves extends JavaPlugin implements Listener, CommandExecutor {

    private NamespacedKey KEY_OWNER, KEY_TIME;
    private long graveDuration;   // тиков (20 мин = 24000)
    private int expTax;           // штраф в уровнях
    private boolean active;       // система вкл/выкл (для ВСЕХ игроков)
    private final Map<Location, GraveData> graves = new HashMap<>();

    static final class GraveData {
        final UUID owner;
        final Set<Location> blocks = new HashSet<>();
        BukkitTask expiryTask;
        GraveData(UUID o) { owner = o; }
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        KEY_OWNER = new NamespacedKey(this, "grave_owner");
        KEY_TIME = new NamespacedKey(this, "grave_time");
        graveDuration = getConfig().getLong("grave-duration-ticks", 24000L);
        expTax = getConfig().getInt("exp-tax-levels", 5);
        active = getConfig().getBoolean("active", true);
        getServer().getPluginManager().registerEvents(this, this);
        getCommand("graves").setExecutor(this);
        if (active) forceKeepInvOff();
        getLogger().info("WardenGraves enabled (active=" + active + ")");
    }

    // keepInventory ВЫКЛ во всех мирах (через Bukkit API — /gamerule на сервере сломан)
    private void forceKeepInvOff() {
        for (World w : Bukkit.getWorlds()) w.setGameRule(GameRule.KEEP_INVENTORY, false);
    }

    // ===== 1. Смерть =====
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent e) {
        if (!active) return;
        Player p = e.getEntity();

        // берём вещи ПРЯМО из инвентаря
        List<ItemStack> items = new ArrayList<>();
        collect(items, p.getInventory().getStorageContents());
        collect(items, p.getInventory().getArmorContents());
        ItemStack off = p.getInventory().getItemInOffHand();
        if (off != null && !off.getType().isAir()) items.add(off.clone());

        // АНТИ-ДЮП: форсим отсутствие keepInventory + вручную чистим инвентарь и дроп.
        // Вещи остаются ТОЛЬКО в могиле, что бы ни делали другие плагины/датапаки.
        e.setKeepInventory(false);
        e.getDrops().clear();
        p.getInventory().clear();
        p.getInventory().setArmorContents(null);
        p.getInventory().setItemInOffHand(null);

        // опыт: уровень − налог, орбы не роняем
        e.setKeepLevel(false);
        e.setDroppedExp(0);
        e.setNewLevel(Math.max(0, p.getLevel() - expTax));
        e.setNewExp(0);

        if (items.isEmpty()) return;

        Location loc = safeGraveLoc(p.getLocation());
        try {
            createGrave(loc, p.getUniqueId(), items);
            notifyPlayer(p, loc);
        } catch (Exception ex) {
            getLogger().warning("Не смог создать могилу для " + p.getName() + ": " + ex);
            for (ItemStack it : items) loc.getWorld().dropItemNaturally(loc, it); // вещи не теряем
        }
    }

    // ===== 2. Безопасное место =====
    private Location safeGraveLoc(Location death) {
        World w = death.getWorld();
        int x = death.getBlockX(), z = death.getBlockZ();

        // Энд + падение в пустоту -> главный остров (0,65,0)
        if (w.getEnvironment() == World.Environment.THE_END && death.getY() < 3) {
            x = 0; z = 0;
            death = new Location(w, 0, 64, 0);
        }
        int minY = w.getMinHeight() + 1, maxY = w.getMaxHeight() - 2;
        int y = Math.max(minY, Math.min(death.getBlockY(), maxY));

        // вверх до +15: свободный блок с твёрдым под ним (смерть в лаве/воздухе)
        for (int dy = 0; dy <= 15; dy++) {
            Block spot = w.getBlockAt(x, Math.min(maxY, y + dy), z);
            if (replaceable(spot) && solid(spot.getRelative(BlockFace.DOWN))) return spot.getLocation();
        }
        // вниз до −15: твёрдый пол -> сверху
        for (int dy = 1; dy <= 15; dy++) {
            Block below = w.getBlockAt(x, Math.max(minY, y - dy), z);
            if (solid(below) && replaceable(below.getRelative(BlockFace.UP)))
                return below.getRelative(BlockFace.UP).getLocation();
        }
        // фолбэк над пустотой: платформа
        Block spot = w.getBlockAt(x, y, z);
        spot.getRelative(BlockFace.DOWN).setType(Material.COBBLESTONE);
        return spot.getLocation();
    }

    private void collect(List<ItemStack> out, ItemStack[] arr) {
        for (ItemStack it : arr) if (it != null && !it.getType().isAir()) out.add(it.clone());
    }

    private boolean solid(Block b) { return b.getType().isSolid() && !b.isLiquid(); }
    private boolean replaceable(Block b) { return b.getType().isAir() || b.isLiquid() || !b.getType().isSolid(); }

    // ===== 3. Создание могилы =====
    private void createGrave(Location loc, UUID owner, List<ItemStack> items) {
        List<Block> chests = new ArrayList<>();
        Block c1 = loc.getBlock();
        c1.setType(Material.CHEST);
        chests.add(c1);
        if (items.size() > 27) {                 // не влезает в один -> второй рядом
            Block c2 = adjacentFree(c1);
            c2.setType(Material.CHEST);
            chests.add(c2);
        }
        GraveData g = new GraveData(owner);
        long now = System.currentTimeMillis();
        for (Block b : chests) {
            if (b.getState() instanceof Chest st) {
                st.getPersistentDataContainer().set(KEY_OWNER, PersistentDataType.STRING, owner.toString());
                st.getPersistentDataContainer().set(KEY_TIME, PersistentDataType.LONG, now);
                st.update();
            }
            g.blocks.add(b.getLocation());
            graves.put(b.getLocation(), g);
        }
        // заполнять на следующий тик — tile entity уже готов
        getServer().getScheduler().runTask(this, () -> fillChests(chests, items));
        // 4. таймер деспавна
        g.expiryTask = getServer().getScheduler().runTaskLater(this, () -> expire(g), graveDuration);
    }

    private Block adjacentFree(Block b) {
        for (BlockFace f : new BlockFace[]{BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST})
            if (replaceable(b.getRelative(f))) return b.getRelative(f);
        return b.getRelative(BlockFace.UP);
    }

    private void fillChests(List<Block> chests, List<ItemStack> items) {
        Iterator<ItemStack> it = items.iterator();
        for (Block b : chests) {
            if (!(b.getState() instanceof Chest c)) continue;
            Inventory inv = c.getInventory();
            int slot;
            while (it.hasNext() && (slot = inv.firstEmpty()) != -1) inv.setItem(slot, it.next());
        }
        // переполнение (сундук забит) -> роняем остаток на землю, не теряем
        while (it.hasNext())
            chests.get(0).getWorld().dropItemNaturally(chests.get(0).getLocation().add(0.5, 1, 0.5), it.next());
    }

    // ===== 4. Деспавн по таймеру =====
    private void expire(GraveData g) {
        for (Location loc : new ArrayList<>(g.blocks)) {
            Block b = loc.getBlock();
            if (b.getType() == Material.CHEST && b.getState() instanceof Chest c) {
                for (ItemStack it : c.getInventory().getContents())
                    if (it != null) b.getWorld().dropItemNaturally(loc.clone().add(0.5, 0.5, 0.5), it);
                c.getInventory().clear();
                b.setType(Material.AIR);
            }
            graves.remove(loc);
        }
    }

    private void removeGrave(GraveData g) {
        if (g.expiryTask != null) g.expiryTask.cancel();
        for (Location loc : new ArrayList<>(g.blocks)) {
            Block b = loc.getBlock();
            if (b.getType() == Material.CHEST) {
                b.getWorld().playSound(loc, Sound.BLOCK_CHEST_CLOSE, 1f, 0.8f);
                b.setType(Material.AIR);
            }
            graves.remove(loc);
        }
    }

    private boolean isEmpty(GraveData g) {
        for (Location loc : g.blocks) {
            Block b = loc.getBlock();
            if (b.getType() == Material.CHEST && b.getState() instanceof Chest c && !c.getInventory().isEmpty()) return false;
        }
        return true;
    }

    // ===== 3. Приватность: открывать может только владелец =====
    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getClickedBlock() == null || e.getClickedBlock().getType() != Material.CHEST) return;
        if (!(e.getClickedBlock().getState() instanceof Chest c)) return;
        String owner = c.getPersistentDataContainer().get(KEY_OWNER, PersistentDataType.STRING);
        if (owner == null) return; // обычный сундук
        if (!owner.equals(e.getPlayer().getUniqueId().toString())) {
            e.setCancelled(true);
            e.getPlayer().sendMessage("§cЭто чужая могила!");
        }
    }

    // защита от слома чужими (могила сама уберётся)
    @EventHandler
    public void onBreak(BlockBreakEvent e) {
        if (e.getBlock().getType() != Material.CHEST) return;
        if (!(e.getBlock().getState() instanceof Chest c)) return;
        String owner = c.getPersistentDataContainer().get(KEY_OWNER, PersistentDataType.STRING);
        if (owner == null) return;
        e.setCancelled(true);
        if (owner.equals(e.getPlayer().getUniqueId().toString()))
            e.getPlayer().sendMessage("§eОпустоши могилу — она исчезнет сама.");
        else
            e.getPlayer().sendMessage("§cЭто чужая могила!");
    }

    // ===== 4. Пустая могила ломается сама =====
    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        InventoryHolder h = e.getInventory().getHolder();
        if (!(h instanceof Chest c)) return;
        String owner = c.getPersistentDataContainer().get(KEY_OWNER, PersistentDataType.STRING);
        if (owner == null) return;
        Location loc = c.getLocation();
        GraveData g = graves.get(loc);
        if (g != null) { if (isEmpty(g)) removeGrave(g); }
        else if (c.getInventory().isEmpty()) { // могила из прошлой сессии (после рестарта)
            c.getBlock().getWorld().playSound(loc, Sound.BLOCK_CHEST_CLOSE, 1f, 0.8f);
            c.getBlock().setType(Material.AIR);
        }
    }

    // ===== 5. Оповещение (кликабельно) =====
    private void notifyPlayer(Player p, Location loc) {
        int x = loc.getBlockX(), y = loc.getBlockY(), z = loc.getBlockZ();
        Component msg = Component.text("[WardenSMP] ", NamedTextColor.GOLD)
                .append(Component.text("Твоя могила создана на координатах: ", NamedTextColor.YELLOW))
                .append(Component.text("X: " + x + ", Y: " + y + ", Z: " + z, NamedTextColor.GREEN))
                .append(Component.text(". У тебя есть 20 минут, чтобы забрать вещи!", NamedTextColor.RED))
                .clickEvent(ClickEvent.copyToClipboard(x + " " + y + " " + z))
                .hoverEvent(HoverEvent.showText(Component.text("Нажми — скопировать координаты", NamedTextColor.GRAY)));
        p.sendMessage(msg);
    }

    // ===== Команда управления =====
    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (!s.isOp() && !s.hasPermission("wardengraves.admin")) { s.sendMessage("§cнет прав"); return true; }
        if (a.length == 0) { s.sendMessage("§7/graves on|off|status"); return true; }
        switch (a[0].toLowerCase()) {
            case "on" -> {
                active = true; getConfig().set("active", true); saveConfig(); forceKeepInvOff();
                s.sendMessage("§aМогилы ВКЛючены + keepInventory выключен во всех мирах.");
            }
            case "off" -> {
                active = false; getConfig().set("active", false); saveConfig();
                s.sendMessage("§eМогилы выключены (keepInventory не трогаю — верни вручную если надо).");
            }
            case "status" -> s.sendMessage("§7Могилы: " + (active ? "§aВКЛ" : "§cВЫКЛ")
                    + " §7| активных: " + new HashSet<>(graves.values()).size());
            default -> s.sendMessage("§cнеизвестно");
        }
        return true;
    }
}
