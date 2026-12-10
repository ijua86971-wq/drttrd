package com.uij100.villevent;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.Equippable;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.enchantment.EnchantItemEvent;
import org.bukkit.event.enchantment.PrepareItemEnchantEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.generator.structure.Structure;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.StructureSearchResult;
import org.bukkit.util.Vector;

import java.util.*;

public final class VillEventPlugin extends JavaPlugin implements Listener, CommandExecutor {

    enum Phase { IDLE, LOCATING, GIVING, PROPOSAL, RAID, BOSS }

    record Req(String label, int amount, Set<Material> mats) {
        String text() { return amount + " " + label; }
    }

    private static Req req(String label, int amount, Material... mats) {
        return new Req(label, amount, EnumSet.copyOf(List.of(mats)));
    }

    private static final Structure[] VILLAGES = {
            Structure.VILLAGE_PLAINS, Structure.VILLAGE_DESERT, Structure.VILLAGE_SAVANNA,
            Structure.VILLAGE_SNOWY, Structure.VILLAGE_TAIGA
    };
    private static final Set<Material> GROUND = EnumSet.of(Material.GRASS_BLOCK, Material.DIRT_PATH,
            Material.DIRT, Material.COARSE_DIRT, Material.PODZOL, Material.SAND, Material.RED_SAND,
            Material.SNOW_BLOCK, Material.GRAVEL, Material.SANDSTONE, Material.SMOOTH_SANDSTONE);
    private static final long ELYTRA_LIFE = 10L * 60 * 60 * 1000;
    private static final long STAFF_LIFE = 5L * 60 * 60 * 1000;
    private static final long SWORD_LIFE = 5L * 60 * 60 * 1000;

    private final Random rnd = new Random();
    private List<List<Req>> stages;

    // keys
    private NamespacedKey keyExpire, keyType;
    private AttributeModifier lowGravity;

    // event state
    private Phase phase = Phase.IDLE;
    private int runId = 0;
    private boolean accepting = false;
    private boolean waveTransition = false;
    private boolean enraged = false;
    private World world;
    private Location anchor;
    private Villager groom, bride;
    private int stageIdx;
    private final Set<UUID> participants = new LinkedHashSet<>();
    private final Set<UUID> given = new HashSet<>();
    private final Set<Material> pool = new LinkedHashSet<>();
    private final Set<UUID> eventMobs = new HashSet<>();
    private final Set<UUID> waveMobs = new HashSet<>();
    private final Set<UUID> minions = new HashSet<>();
    private final Set<UUID> protectedVillagers = new HashSet<>();
    private int wave, waveTotal, loopCount;
    private Vindicator boss;
    private BossBar bar;
    private BukkitTask loop;
    private Location doorGroom, doorBride;
    private int slamCd, lightningCd, minionCd, leapCd;

    // hero sword attack-cooldown sampling
    private final Map<UUID, Float> cooldowns = new HashMap<>();
    private boolean inSweep = false;

    // ------------------------------------------------------------------ setup

    @Override
    public void onEnable() {
        saveDefaultConfig();
        keyExpire = new NamespacedKey(this, "hero_expire");
        keyType = new NamespacedKey(this, "hero_type");
        lowGravity = new AttributeModifier(new NamespacedKey(this, "low_gravity"), -0.75,
                AttributeModifier.Operation.MULTIPLY_SCALAR_1);

        stages = List.of(
                List.of(req("red dye", 1, Material.RED_DYE),
                        req("red flower", 1, Material.POPPY, Material.RED_TULIP),
                        req("steak", 1, Material.COOKED_BEEF),
                        req("apple", 1, Material.APPLE)),
                List.of(req("diamonds", 10, Material.DIAMOND),
                        req("diamond helmet", 1, Material.DIAMOND_HELMET),
                        req("emeralds", 50, Material.EMERALD)),
                List.of(req("Elytra", 1, Material.ELYTRA),
                        req("emerald block", 1, Material.EMERALD_BLOCK),
                        req("diamond boots", 1, Material.DIAMOND_BOOTS)));

        getServer().getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("villevent")).setExecutor(this);
        Objects.requireNonNull(getCommand("givethevill")).setExecutor(this);

        // sample attack cooldown every tick (value just before an attack resets it)
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) cooldowns.put(p.getUniqueId(), p.getAttackCooldown());
        }, 1, 1);
        // hero item expiry sweep
        Bukkit.getScheduler().runTaskTimer(this, this::sweepExpired, 200, 400);
    }

    @Override
    public void onDisable() {
        if (phase != Phase.IDLE) finish(false);
    }

    // --------------------------------------------------------------- commands

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("Players only.");
            return true;
        }
        if (cmd.getName().equalsIgnoreCase("herorewards")) {
            if (!isAllowed(p)) {
                p.sendMessage(Component.text("You can't use this command.", NamedTextColor.RED));
                return true;
            }
            Collection<? extends Player> targets;
            if (args.length > 0) {
                Player t = Bukkit.getPlayerExact(args[0]);
                if (t == null) {
                    p.sendMessage(Component.text("That player isn't online.", NamedTextColor.RED));
                    return true;
                }
                targets = List.of(t);
            } else {
                targets = Bukkit.getOnlinePlayers();
            }
            for (Player t : targets) giveRewards(t);
            p.sendMessage(Component.text("Gave the hero rewards to " + targets.size() + " player(s).", NamedTextColor.GREEN));
            return true;
        }
        if (cmd.getName().equalsIgnoreCase("villevent")) {
            boolean ok = isAllowed(p);
            if (!ok) {
                p.sendMessage(Component.text("You can't use this command.", NamedTextColor.RED));
                return true;
            }
            if (args.length > 0 && args[0].equalsIgnoreCase("stop")) {
                if (phase == Phase.IDLE) p.sendMessage(Component.text("No event running.", NamedTextColor.RED));
                else {
                    finish(false);
                    Bukkit.broadcast(Component.text("The village event was stopped.", NamedTextColor.RED));
                }
                return true;
            }
            if (phase != Phase.IDLE) {
                p.sendMessage(Component.text("An event is already running. Use /villevent stop", NamedTextColor.RED));
                return true;
            }
            startEvent();
            return true;
        }
        giveToVillager(p);
        return true;
    }

    private boolean isAllowed(Player p) {
        return getConfig().getStringList("allowed-users").stream().anyMatch(n -> n.equalsIgnoreCase(p.getName()));
    }

    private void giveRewards(Player p) {
        for (ItemStack it : List.of(createHeroElytra(), createHeroSword(), createEvokerStaff())) {
            Map<Integer, ItemStack> left = p.getInventory().addItem(it);
            left.values().forEach(x -> p.getWorld().dropItemNaturally(p.getLocation(), x));
        }
        p.sendMessage(Component.text("You received the Hero Elytra (10h), Hero Sword (5h) and Evoker Staff (5h)!",
                NamedTextColor.GOLD));
        p.playSound(p, Sound.ENTITY_PLAYER_LEVELUP, 1f, 1f);
    }

    // ------------------------------------------------------------ start event

    private void startEvent() {
        world = Bukkit.getWorlds().get(0);
        phase = Phase.LOCATING;
        runId++;
        Bukkit.broadcast(Component.text("A village event is starting... searching for a village!", NamedTextColor.GOLD));
        locate(0, runId);
    }

    private void locate(int attempt, int id) {
        if (id != runId || phase != Phase.LOCATING) return;
        if (attempt >= 15) {
            Bukkit.broadcast(Component.text("Couldn't find a village. Try /villevent again.", NamedTextColor.RED));
            phase = Phase.IDLE;
            return;
        }
        Location origin = new Location(world, rnd.nextInt(-6000, 6000), 64, rnd.nextInt(-6000, 6000));
        Location best = null;
        double bestD = Double.MAX_VALUE;
        for (Structure s : VILLAGES) {
            StructureSearchResult r = world.locateNearestStructure(origin, s, 48, false);
            if (r == null) continue;
            Location l = r.getLocation();
            double d = l.distanceSquared(new Location(world, origin.getX(), l.getY(), origin.getZ()));
            if (d < bestD) { bestD = d; best = l; }
        }
        if (best == null) {
            Bukkit.getScheduler().runTaskLater(this, () -> locate(attempt + 1, id), 2);
            return;
        }
        final Location village = best;
        world.getChunkAtAsync(village.getBlockX() >> 4, village.getBlockZ() >> 4).thenAccept(c ->
                Bukkit.getScheduler().runTask(this, () -> {
                    if (id == runId && phase == Phase.LOCATING) begin(village);
                }));
    }

    private int ground(int x, int z) {
        return world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
    }

    private boolean openArea(int x, int y, int z) {
        for (int dx = -3; dx <= 6; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                int h = ground(x + dx, z + dz);
                if (Math.abs(h - y) > 1) return false;
                if (!world.getBlockAt(x + dx, h + 1, z + dz).isPassable()) return false;
                if (!world.getBlockAt(x + dx, h + 2, z + dz).isPassable()) return false;
            }
        }
        return true;
    }

    private Location findOpenSpot(Location c) {
        for (int i = 0; i < 80; i++) {
            int x = c.getBlockX() + rnd.nextInt(-16, 17);
            int z = c.getBlockZ() + rnd.nextInt(-16, 17);
            int y = ground(x, z);
            if (!GROUND.contains(world.getBlockAt(x, y, z).getType())) continue;
            if (openArea(x, y, z)) return new Location(world, x + 0.5, y + 1, z + 0.5);
        }
        int y = ground(c.getBlockX(), c.getBlockZ());
        return new Location(world, c.getBlockX() + 0.5, y + 1, c.getBlockZ() + 0.5);
    }

    private void begin(Location village) {
        anchor = findOpenSpot(village);
        participants.clear();
        given.clear();
        pool.clear();
        eventMobs.clear();
        waveMobs.clear();
        minions.clear();
        stageIdx = 0;
        enraged = false;
        waveTransition = false;

        // teleport everybody, facing the villager (villager is east of the anchor)
        for (Player p : Bukkit.getOnlinePlayers()) {
            int x = anchor.getBlockX() + rnd.nextInt(-3, 1);
            int z = anchor.getBlockZ() + rnd.nextInt(-3, 4);
            Location l = new Location(world, x + 0.5, ground(x, z) + 1, z + 0.5, -90f, 0f);
            p.teleport(l);
            participants.add(p.getUniqueId());
            applyGravity(p);
        }

        int vx = anchor.getBlockX() + 4;
        Location vl = new Location(world, vx + 0.5, ground(vx, anchor.getBlockZ()) + 1,
                anchor.getBlockZ() + 0.5, 90f, 0f);
        groom = world.spawn(vl, Villager.class, v -> {
            v.setAI(false);
            v.setInvulnerable(true);
            v.setProfession(Villager.Profession.FARMER);
            v.customName(Component.text("Villager", NamedTextColor.GREEN));
            v.setCustomNameVisible(true);
        });

        phase = Phase.GIVING;
        accepting = false;
        runId++;
        loop = Bukkit.getScheduler().runTaskTimer(this, this::tick, 10, 10);
        Bukkit.broadcast(Component.text("You were teleported to a village!", NamedTextColor.GOLD));
        after(40, () -> announceStage(0));
    }

    // ----------------------------------------------------------- give phase

    private String listText(List<Req> reqs) {
        List<String> parts = new ArrayList<>();
        for (Req r : reqs) parts.add(r.text());
        if (parts.size() == 1) return parts.get(0);
        return String.join(", ", parts.subList(0, parts.size() - 1)) + " and " + parts.get(parts.size() - 1);
    }

    private void announceStage(int idx) {
        List<Req> reqs = stages.get(idx);
        String list = listText(reqs);
        switch (idx) {
            case 0 -> speak("Villager", "I need help, I forgot my items and a pillager burned it, and the items are: " + list + ".");
            case 1 -> speak("Villager", "Thank you so much! But I also need more: " + list + ".");
            default -> speak("Villager", "OMG THANK YOUUUU!!! But lastly I need: " + list + ".");
        }
        Bukkit.broadcast(Component.text("Everyone must have these items and type /givethevill  (" + list + ")", NamedTextColor.YELLOW));
        given.clear();
        accepting = true;
    }

    private int countMats(Inventory inv, Set<Material> mats) {
        int n = 0;
        for (ItemStack s : inv.getContents()) if (s != null && mats.contains(s.getType())) n += s.getAmount();
        return n;
    }

    private Material removeMats(PlayerInventory inv, Set<Material> mats, int amount) {
        Material first = null;
        int left = amount;
        ItemStack[] c = inv.getContents();
        for (int i = 0; i < c.length && left > 0; i++) {
            ItemStack s = c[i];
            if (s == null || !mats.contains(s.getType())) continue;
            if (first == null) first = s.getType();
            int take = Math.min(left, s.getAmount());
            left -= take;
            if (take == s.getAmount()) inv.setItem(i, null);
            else { s.setAmount(s.getAmount() - take); inv.setItem(i, s); }
        }
        return first;
    }

    private void giveToVillager(Player p) {
        if (phase != Phase.GIVING || !accepting) {
            p.sendMessage(Component.text("The villager doesn't need anything right now.", NamedTextColor.RED));
            return;
        }
        UUID id = p.getUniqueId();
        if (!participants.contains(id)) {
            p.sendMessage(Component.text("You weren't part of this event.", NamedTextColor.RED));
            return;
        }
        if (given.contains(id)) {
            p.sendMessage(Component.text("You already gave your items. Waiting for the others...", NamedTextColor.YELLOW));
            return;
        }
        List<Req> reqs = stages.get(stageIdx);
        List<String> missing = new ArrayList<>();
        for (Req r : reqs) {
            int have = countMats(p.getInventory(), r.mats());
            if (have < r.amount()) missing.add((r.amount() - have) + " more " + r.label());
        }
        if (!missing.isEmpty()) {
            p.sendMessage(Component.text("You are missing: " + String.join(", ", missing), NamedTextColor.RED));
            return;
        }
        for (Req r : reqs) {
            Material m = removeMats(p.getInventory(), r.mats(), r.amount());
            if (m != null) pool.add(m);
        }
        given.add(id);
        groom.swingMainHand();
        world.spawnParticle(Particle.HAPPY_VILLAGER, groom.getLocation().add(0, 1.5, 0), 15, 0.4, 0.4, 0.4, 0);
        world.playSound(groom.getLocation(), Sound.ENTITY_VILLAGER_YES, 1f, 1f);
        Bukkit.broadcast(Component.text(p.getName() + " gave the items (" + given.size() + "/" + participants.size() + ")",
                NamedTextColor.GREEN));
        checkComplete();
    }

    private void checkComplete() {
        if (phase == Phase.GIVING && accepting && !participants.isEmpty() && given.containsAll(participants)) {
            accepting = false;
            stageIdx++;
            if (stageIdx >= stages.size()) after(30, this::proposal);
            else after(30, () -> announceStage(stageIdx));
        }
    }

    // -------------------------------------------------------------- proposal

    private void proposal() {
        phase = Phase.PROPOSAL;
        int t = 0;
        speak("Villager", "Thank you, I must be ready now!");

        t += 40;
        after(t, () -> {
            Location s = groom.getLocation().add(14, 0, 0);
            s.setY(ground(s.getBlockX(), s.getBlockZ()) + 1);
            bride = world.spawn(s, Villager.class, v -> {
                v.setInvulnerable(true);
                v.setProfession(Villager.Profession.LIBRARIAN);
                v.customName(Component.text("Girl Villager", NamedTextColor.LIGHT_PURPLE));
                v.setCustomNameVisible(true);
                v.getEquipment().setItemInMainHand(new ItemStack(Material.POPPY));
            });
            narrate("A girl villager is walking over...");
        });
        for (int k = 0; k < 7; k++) {
            t += 20;
            after(t, () -> {
                if (bride != null) bride.getPathfinder().moveTo(groom.getLocation().add(1.5, 0, 0), 1.1);
            });
        }
        t += 40;
        after(t, () -> {
            bride.setAI(false);
            if (bride.getLocation().distance(groom.getLocation()) > 3)
                bride.teleport(groom.getLocation().add(1.5, 0, 0));
            face(bride, groom.getLocation());
            face(groom, bride.getLocation());
            AttributeInstance sc = groom.getAttribute(Attribute.SCALE);
            if (sc != null) sc.setBaseValue(0.7);   // "kneeling"
            groom.getEquipment().setItemInMainHand(new ItemStack(Material.EMERALD));
            narrate("The villager kneels down and holds out an emerald...");
            world.playSound(groom.getLocation(), Sound.ENTITY_VILLAGER_CELEBRATE, 1f, 1f);
        });

        // use everything everybody gave
        t += 40;
        int i = 0;
        for (Material m : pool) {
            final Material mat = m;
            after(t + i * 25L, () -> {
                groom.getEquipment().setItemInMainHand(new ItemStack(mat));
                groom.swingMainHand();
                narrate("He uses the " + mat.name().toLowerCase().replace('_', ' ') + " for the proposal!");
                world.spawnParticle(Particle.HAPPY_VILLAGER, groom.getLocation().add(0, 1, 0), 12, 0.5, 0.5, 0.5, 0);
                world.playSound(groom.getLocation(), Sound.ENTITY_VILLAGER_YES, 1f, 1.3f);
            });
            i++;
        }
        t += i * 25 + 20;
        after(t, () -> groom.getEquipment().setItemInMainHand(new ItemStack(Material.EMERALD)));

        // bride jumps in excitement
        for (int j = 0; j < 3; j++) {
            t += 12;
            after(t, () -> {
                bride.setAI(true);
                bride.setVelocity(new Vector(0, 0.45, 0));
                world.spawnParticle(Particle.HEART, bride.getLocation().add(0, 2, 0), 6, 0.3, 0.3, 0.3, 0);
                world.playSound(bride.getLocation(), Sound.ENTITY_VILLAGER_CELEBRATE, 1f, 1.4f);
            });
        }
        t += 30;
        after(t, () -> speak("Villager", "Dear villager, will you marry me?"));
        t += 50;
        after(t, () -> {
            speak("Girl Villager", "YES!");
            bride.setVelocity(new Vector(0, 0.5, 0));
            world.playSound(bride.getLocation(), Sound.ENTITY_VILLAGER_YES, 1f, 1.5f);
        });
        t += 40;
        after(t, () -> {
            AttributeInstance sc = groom.getAttribute(Attribute.SCALE);
            if (sc != null) sc.setBaseValue(1.0);
            bride.setAI(false);
            bride.teleport(groom.getLocation().add(0.6, 0, 0));
            face(bride, groom.getLocation());
            face(groom, bride.getLocation());
            narrate("They hug!");
            world.spawnParticle(Particle.HEART, groom.getLocation().add(0.3, 2, 0), 25, 0.6, 0.5, 0.6, 0);
            world.playSound(groom.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.2f);
        });
        t += 60;
        after(t, this::pillagerArrives);
    }

    private void pillagerArrives() {
        final Location target = groom.getLocation().clone();
        Location start = target.clone().add(50, 35, 0);
        Pillager captain = world.spawn(start, Pillager.class, pl -> {
            pl.customName(Component.text("Pillager Captain", NamedTextColor.DARK_RED));
            pl.setCustomNameVisible(true);
            pl.setPatrolLeader(true);
            pl.setGravity(false);
            pl.setRemoveWhenFarAway(false);
            pl.setCanPickupItems(false);
            eventMobs.add(pl.getUniqueId());
        });
        waveMobs.add(captain.getUniqueId());
        narrate("A pillager is flying towards the village!");
        final int id = runId;
        new org.bukkit.scheduler.BukkitRunnable() {
            int ticks = 0;
            @Override public void run() {
                if (id != runId || captain.isDead()) { cancel(); return; }
                ticks++;
                Vector dir = target.toVector().add(new Vector(0, 3, 0)).subtract(captain.getLocation().toVector());
                if (dir.length() < 7 || ticks > 160) {
                    captain.setGravity(true);
                    cancel();
                    speak("Pillager Captain", "BURN IT ALL! RAID!!!");
                    startRaid();
                    return;
                }
                captain.setVelocity(dir.normalize().multiply(1.1));
                world.spawnParticle(Particle.FLAME, captain.getLocation(), 4, 0.2, 0.2, 0.2, 0.01);
            }
        }.runTaskTimer(this, 0, 1);
    }

    // ------------------------------------------------------------------ raid

    private void startRaid() {
        phase = Phase.RAID;
        for (Entity e : world.getNearbyEntities(anchor, 80, 80, 80)) {
            if (e instanceof Villager v) {
                v.setInvulnerable(true);
                protectedVillagers.add(v.getUniqueId());
            }
        }
        groom.setAI(true);
        bride.setAI(true);
        doorGroom = nearestDoor(groom.getLocation(), 40);
        doorBride = nearestDoor(bride.getLocation(), 40);
        speak("Girl Villager", "Run to the houses!!");
        for (int k = 0; k < 8; k++) {
            after(k * 30L, () -> {
                if (doorGroom != null) groom.getPathfinder().moveTo(doorGroom, 1.4);
                if (doorBride != null) bride.getPathfinder().moveTo(doorBride, 1.4);
            });
        }
        bar = BossBar.bossBar(Component.text("Wave 1/10", NamedTextColor.RED), 1f,
                BossBar.Color.RED, BossBar.Overlay.PROGRESS);
        Bukkit.getServer().showBossBar(bar);
        startWave(1);
    }

    private Location nearestDoor(Location c, int r) {
        Location best = null;
        double bd = Double.MAX_VALUE;
        for (int x = -r; x <= r; x++)
            for (int z = -r; z <= r; z++)
                for (int y = -3; y <= 3; y++) {
                    Block b = world.getBlockAt(c.getBlockX() + x, c.getBlockY() + y, c.getBlockZ() + z);
                    if (Tag.DOORS.isTagged(b.getType())) {
                        double d = b.getLocation().distanceSquared(c);
                        if (d < bd) { bd = d; best = b.getLocation().add(0.5, 0, 0.5); }
                    }
                }
        return best;
    }

    private Location ring(double min, double max) {
        double a = rnd.nextDouble() * Math.PI * 2;
        double r = min + rnd.nextDouble() * (max - min);
        int x = (int) Math.round(anchor.getX() + Math.cos(a) * r);
        int z = (int) Math.round(anchor.getZ() + Math.sin(a) * r);
        return new Location(world, x + 0.5, ground(x, z) + 1, z + 0.5);
    }

    private void scale(LivingEntity m, int w) {
        double hp = 1 + 0.15 * (w - 1), dmg = 1 + 0.10 * (w - 1);
        AttributeInstance a = m.getAttribute(Attribute.MAX_HEALTH);
        if (a != null) { a.setBaseValue(a.getBaseValue() * hp); m.setHealth(a.getValue()); }
        AttributeInstance d = m.getAttribute(Attribute.ATTACK_DAMAGE);
        if (d != null) d.setBaseValue(d.getBaseValue() * dmg);
    }

    private <T extends LivingEntity> void spawnRaider(Class<T> type, int w) {
        T e = world.spawn(ring(28, 38), type, m -> {
            eventMobs.add(m.getUniqueId());
            m.setRemoveWhenFarAway(false);
            m.setCanPickupItems(false);
            scale(m, w);
        });
        waveMobs.add(e.getUniqueId());
    }

    private void startWave(int w) {
        wave = w;
        waveTransition = false;
        if (w >= 10) { spawnBoss(); return; }
        int pillagers = 2 + w;
        int vind = w >= 2 ? w - 1 : 0;
        int witches = w >= 3 ? (w - 1) / 2 : 0;
        int ravagers = w >= 5 ? (w - 3) / 2 : 0;
        int evokers = w >= 6 ? (w - 4) / 2 : 0;
        for (int i = 0; i < pillagers; i++) spawnRaider(Pillager.class, w);
        for (int i = 0; i < vind; i++) spawnRaider(Vindicator.class, w);
        for (int i = 0; i < witches; i++) spawnRaider(Witch.class, w);
        for (int i = 0; i < ravagers; i++) spawnRaider(Ravager.class, w);
        for (int i = 0; i < evokers; i++) spawnRaider(Evoker.class, w);
        waveTotal = waveMobs.size();
        Bukkit.getServer().showTitle(Title.title(
                Component.text("Wave " + w + "/10", NamedTextColor.RED),
                Component.text(waveTotal + " raiders incoming!", NamedTextColor.GOLD)));
        world.playSound(anchor, Sound.ENTITY_RAVAGER_ROAR, 3f, 0.8f);
    }

    // ------------------------------------------------------------------ boss

    private void spawnBoss() {
        phase = Phase.BOSS;
        enraged = false;
        slamCd = 5; lightningCd = 8; minionCd = 10; leapCd = 7;
        boss = world.spawn(ring(25, 30), Vindicator.class, v -> {
            eventMobs.add(v.getUniqueId());
            setAttr(v, Attribute.SCALE, 3.5);
            setAttr(v, Attribute.MAX_HEALTH, 1000);
            setAttr(v, Attribute.ATTACK_DAMAGE, 18);
            setAttr(v, Attribute.MOVEMENT_SPEED, 0.32);
            setAttr(v, Attribute.ARMOR, 15);
            setAttr(v, Attribute.KNOCKBACK_RESISTANCE, 1.0);
            setAttr(v, Attribute.FOLLOW_RANGE, 80);
            v.setHealth(1000);
            v.setRemoveWhenFarAway(false);
            v.setCanPickupItems(false);
            v.customName(Component.text("Villager Slayer Titan", NamedTextColor.DARK_RED));
            v.setCustomNameVisible(true);
            v.getEquipment().setItemInMainHand(new ItemStack(Material.NETHERITE_AXE));
        });
        waveMobs.clear();
        waveMobs.add(boss.getUniqueId());
        waveTotal = 1;
        bar.name(Component.text("WAVE 10 - VILLAGER SLAYER TITAN", NamedTextColor.DARK_RED));
        bar.color(BossBar.Color.PURPLE);
        bar.overlay(BossBar.Overlay.NOTCHED_10);
        Bukkit.getServer().showTitle(Title.title(
                Component.text("WAVE 10", NamedTextColor.DARK_RED),
                Component.text("THE VILLAGER SLAYER TITAN", NamedTextColor.RED)));
        world.playSound(anchor, Sound.ENTITY_ENDER_DRAGON_GROWL, 4f, 0.6f);
    }

    private void setAttr(LivingEntity e, Attribute a, double v) {
        AttributeInstance ai = e.getAttribute(a);
        if (ai != null) ai.setBaseValue(v);
    }

    private void bossTick() {
        if (boss == null || boss.isDead()) return;
        double ratio = boss.getHealth() / Objects.requireNonNull(boss.getAttribute(Attribute.MAX_HEALTH)).getValue();
        bar.progress((float) Math.max(0, Math.min(1, ratio)));
        world.spawnParticle(Particle.SOUL_FIRE_FLAME, boss.getLocation().add(0, 3, 0), 12, 1.2, 2, 1.2, 0.01);

        if (!enraged && ratio < 0.5) {
            enraged = true;
            setAttr(boss, Attribute.MOVEMENT_SPEED, 0.42);
            setAttr(boss, Attribute.ATTACK_DAMAGE, 26);
            boss.setGlowing(true);
            Bukkit.broadcast(Component.text("THE TITAN IS ENRAGED!", NamedTextColor.DARK_RED, TextDecoration.BOLD));
            world.playSound(boss.getLocation(), Sound.ENTITY_RAVAGER_ROAR, 4f, 0.5f);
        }
        int step = enraged ? 2 : 1;
        if ((slamCd -= step) <= 0) { slam(); slamCd = 8; }
        if ((lightningCd -= step) <= 0) { lightning(); lightningCd = 12; }
        if ((minionCd -= step) <= 0) { summonMinions(); minionCd = 15; }
        if ((leapCd -= step) <= 0) { leap(); leapCd = 10; }
    }

    private Player nearestPlayer(Location l, double r) {
        Player best = null;
        double bd = r * r;
        for (Player p : world.getPlayers()) {
            if (p.getGameMode() != GameMode.SURVIVAL && p.getGameMode() != GameMode.ADVENTURE) continue;
            double d = p.getLocation().distanceSquared(l);
            if (d < bd) { bd = d; best = p; }
        }
        return best;
    }

    private void slam() {
        Location c = boss.getLocation();
        world.playSound(c, Sound.ENTITY_GENERIC_EXPLODE, 4f, 0.7f);
        for (int r = 2; r <= 12; r += 2)
            for (int a = 0; a < 24; a++) {
                double ang = a * Math.PI / 12;
                world.spawnParticle(Particle.EXPLOSION, c.clone().add(Math.cos(ang) * r, 0.3, Math.sin(ang) * r), 1);
            }
        for (Player p : world.getPlayers()) {
            if (p.getLocation().distance(c) > 12) continue;
            p.damage(12, boss);
            Vector v = p.getLocation().toVector().subtract(c.toVector()).setY(0);
            if (v.lengthSquared() == 0) v = new Vector(1, 0, 0);
            p.setVelocity(v.normalize().multiply(1.3).setY(0.9));
        }
    }

    private void lightning() {
        List<Player> targets = new ArrayList<>(world.getPlayers());
        targets.removeIf(p -> p.getGameMode() != GameMode.SURVIVAL && p.getGameMode() != GameMode.ADVENTURE);
        Collections.shuffle(targets, rnd);
        for (Player p : targets.subList(0, Math.min(3, targets.size()))) {
            final Location l = p.getLocation().clone();
            p.sendActionBar(Component.text("Lightning incoming - MOVE!", NamedTextColor.YELLOW));
            world.spawnParticle(Particle.END_ROD, l, 50, 1, 0.1, 1, 0.02);
            after(20, () -> {
                world.strikeLightningEffect(l);   // visual only, no fire
                for (Player q : world.getPlayers())
                    if (q.getLocation().distance(l) <= 3.5) q.damage(10, boss);
            });
        }
    }

    private void summonMinions() {
        minions.removeIf(id -> Bukkit.getEntity(id) == null);
        if (minions.size() >= 9) return;
        Bukkit.broadcast(Component.text("The Titan summons minions!", NamedTextColor.RED));
        for (int i = 0; i < 3; i++) {
            Location l = boss.getLocation().add(rnd.nextInt(-4, 5), 0, rnd.nextInt(-4, 5));
            l.setY(ground(l.getBlockX(), l.getBlockZ()) + 1);
            Vindicator m = world.spawn(l, Vindicator.class, v -> {
                eventMobs.add(v.getUniqueId());
                v.setRemoveWhenFarAway(false);
                scale(v, 5);
            });
            minions.add(m.getUniqueId());
        }
    }

    private void leap() {
        Player t = nearestPlayer(boss.getLocation(), 35);
        if (t == null) return;
        Vector v = t.getLocation().toVector().subtract(boss.getLocation().toVector()).setY(0);
        if (v.lengthSquared() == 0) return;
        boss.setVelocity(v.normalize().multiply(1.5).setY(0.9));
        world.playSound(boss.getLocation(), Sound.ENTITY_RAVAGER_ROAR, 3f, 1f);
    }

    // ------------------------------------------------------------- main loop

    private void tick() {
        loopCount++;
        if (phase == Phase.IDLE) return;

        if (phase == Phase.GIVING && groom != null && groom.isValid()) {
            Player t = Bukkit.getPlayerExact(getConfig().getString("look-at-player", "laithalqawasmeh"));
            if (t == null || !participants.contains(t.getUniqueId())) {
                t = null;
                for (UUID id : participants) { Player p = Bukkit.getPlayer(id); if (p != null) { t = p; break; } }
            }
            if (t != null) face(groom, t.getEyeLocation());
        }

        if (phase == Phase.RAID || phase == Phase.BOSS) {
            waveMobs.removeIf(id -> { Entity e = Bukkit.getEntity(id); return e == null || e.isDead(); });
            if (loopCount % 4 == 0) {
                for (UUID id : waveMobs) {
                    if (Bukkit.getEntity(id) instanceof Mob m && m.getTarget() == null) {
                        Player p = nearestPlayer(m.getLocation(), 70);
                        if (p != null) m.setTarget(p);
                    }
                }
            }
        }
        if (phase == Phase.RAID) {
            bar.progress(waveTotal == 0 ? 0f : Math.max(0f, Math.min(1f, waveMobs.size() / (float) waveTotal)));
            bar.name(Component.text("Wave " + wave + "/10 - " + waveMobs.size() + " raiders left", NamedTextColor.RED));
            if (waveMobs.isEmpty() && !waveTransition) {
                waveTransition = true;
                Bukkit.broadcast(Component.text("Wave " + wave + " cleared! Next wave in 5 seconds...", NamedTextColor.GREEN));
                after(100, () -> startWave(wave + 1));
            }
        }
        if (phase == Phase.BOSS && loopCount % 2 == 0) bossTick();
    }

    // ------------------------------------------------------------- finishing

    private void victory() {
        speak("Villager", "You saved our village! Thank you, heroes! Take your rewards!");
        Bukkit.getServer().showTitle(Title.title(
                Component.text("VICTORY!", NamedTextColor.GOLD),
                Component.text("You defeated the Titan", NamedTextColor.YELLOW)));
        for (UUID id : participants) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;
            giveRewards(p);
        }
        finish(true);
    }

    private void finish(boolean victory) {
        phase = Phase.IDLE;
        runId++;
        accepting = false;
        if (loop != null) { loop.cancel(); loop = null; }
        if (bar != null) { Bukkit.getServer().hideBossBar(bar); bar = null; }
        for (Player p : Bukkit.getOnlinePlayers()) removeGravity(p);
        for (UUID id : eventMobs) {
            Entity e = Bukkit.getEntity(id);
            if (e != null) e.remove();
        }
        for (UUID id : protectedVillagers) {
            if (Bukkit.getEntity(id) instanceof Villager v) v.setInvulnerable(false);
        }
        final Villager g = groom, b = bride;
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (g != null) g.remove();
            if (b != null) b.remove();
        }, victory ? 200 : 1);
        eventMobs.clear(); waveMobs.clear(); minions.clear(); protectedVillagers.clear();
        participants.clear(); given.clear(); pool.clear();
        boss = null; groom = null; bride = null;
    }

    // ---------------------------------------------------------- helper utils

    private void after(long ticks, Runnable r) {
        final int id = runId;
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (id == runId && phase != Phase.IDLE) r.run();
        }, ticks);
    }

    private void speak(String who, String msg) {
        NamedTextColor c = who.startsWith("Pillager") ? NamedTextColor.DARK_RED
                : who.startsWith("Girl") ? NamedTextColor.LIGHT_PURPLE : NamedTextColor.GREEN;
        Bukkit.broadcast(Component.text("<" + who + "> ", c).append(Component.text(msg, NamedTextColor.WHITE)));
    }

    private void narrate(String msg) {
        Bukkit.broadcast(Component.text("* " + msg + " *", NamedTextColor.GRAY, TextDecoration.ITALIC));
    }

    private void face(Entity e, Location target) {
        Location l = e.getLocation();
        l.setDirection(target.toVector().subtract(l.toVector()));
        e.setRotation(l.getYaw(), l.getPitch());
    }

    private void applyGravity(Player p) {
        AttributeInstance a = p.getAttribute(Attribute.GRAVITY);
        if (a == null) return;
        a.removeModifier(lowGravity);
        a.addTransientModifier(lowGravity);
    }

    private void removeGravity(Player p) {
        AttributeInstance a = p.getAttribute(Attribute.GRAVITY);
        if (a != null) a.removeModifier(lowGravity);
    }

    private boolean active() { return phase != Phase.IDLE && phase != Phase.LOCATING; }

    // --------------------------------------------------------------- events

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        if (active()) applyGravity(e.getPlayer());
        purge(e.getPlayer().getInventory());
        purge(e.getPlayer().getEnderChest());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        if (!active()) return;
        participants.remove(e.getPlayer().getUniqueId());
        given.remove(e.getPlayer().getUniqueId());
        if (participants.isEmpty()) {
            finish(false);
            return;
        }
        checkComplete();
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        if (!active() || anchor == null) return;
        e.setRespawnLocation(anchor.clone());
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTaskLater(this, () -> { if (active()) applyGravity(p); }, 2);
    }

    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent e) {
        if (!active()) return;
        e.setKeepInventory(true);
        e.setKeepLevel(true);
        e.getDrops().clear();
        e.setDroppedExp(0);
    }

    @EventHandler(ignoreCancelled = true)
    public void onFall(EntityDamageEvent e) {
        if (active() && e.getEntity() instanceof Player && e.getCause() == EntityDamageEvent.DamageCause.FALL)
            e.setCancelled(true);
    }

    @EventHandler
    public void onMobDeath(EntityDeathEvent e) {
        UUID id = e.getEntity().getUniqueId();
        if (eventMobs.remove(id)) {
            e.getDrops().clear();
            e.setDroppedExp(0);
        }
        waveMobs.remove(id);
        if (boss != null && id.equals(boss.getUniqueId()) && phase == Phase.BOSS) victory();
    }

    // the plugin does nothing to the world
    @EventHandler
    public void onExplode(EntityExplodeEvent e) {
        if (eventMobs.contains(e.getEntity().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler
    public void onBlockChange(EntityChangeBlockEvent e) {
        if (eventMobs.contains(e.getEntity().getUniqueId())) e.setCancelled(true);
    }

    // ------------------------------------------------------------ hero items

    private ItemStack hero(Material m, String name, NamedTextColor color, String type, long life, String model) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        meta.displayName(Component.text(name, color, TextDecoration.BOLD).decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(
                Component.text("Reward for saving the village", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("Disappears " + (life / 3600000L) + " hours after you get it", NamedTextColor.RED)
                        .decoration(TextDecoration.ITALIC, false)));
        meta.setUnbreakable(true);
        meta.getPersistentDataContainer().set(keyExpire, PersistentDataType.LONG, System.currentTimeMillis() + life);
        meta.getPersistentDataContainer().set(keyType, PersistentDataType.STRING, type);
        if (getConfig().getBoolean("use-custom-models")) meta.setItemModel(new NamespacedKey("villevent", model));
        it.setItemMeta(meta);
        if (m == Material.ELYTRA && getConfig().getBoolean("use-custom-models")) {
            // makes the WORN elytra use the black texture from the resource pack
            it.setData(DataComponentTypes.EQUIPPABLE, Equippable.equippable(EquipmentSlot.CHEST)
                    .assetId(Key.key("villevent", "hero_elytra"))
                    .equipSound(Key.key("minecraft", "item.armor.equip_elytra"))
                    .build());
        }
        return it;
    }

    private ItemStack createHeroElytra() {
        return hero(Material.ELYTRA, "Hero Elytra", NamedTextColor.DARK_GRAY, "elytra", ELYTRA_LIFE, "hero_elytra");
    }

    private ItemStack createHeroSword() {
        return hero(Material.NETHERITE_SWORD, "Hero Sword", NamedTextColor.BLUE, "sword", SWORD_LIFE, "hero_sword");
    }

    private ItemStack createEvokerStaff() {
        return hero(Material.BLAZE_ROD, "Evoker Staff", NamedTextColor.GREEN, "staff", STAFF_LIFE, "hero_staff");
    }

    // only the elytra can't be enchanted (sword and staff can)
    private boolean noEnchant(ItemStack s) {
        return isHero(s) && "elytra".equals(s.getItemMeta().getPersistentDataContainer().get(keyType, PersistentDataType.STRING));
    }

    private boolean isStaff(ItemStack s) {
        return isHero(s) && "staff".equals(s.getItemMeta().getPersistentDataContainer().get(keyType, PersistentDataType.STRING));
    }

    private boolean isHero(ItemStack s) {
        return s != null && s.hasItemMeta() && s.getItemMeta().getPersistentDataContainer().has(keyExpire, PersistentDataType.LONG);
    }

    private boolean isHeroSword(ItemStack s) {
        return isHero(s) && "sword".equals(s.getItemMeta().getPersistentDataContainer().get(keyType, PersistentDataType.STRING));
    }

    private boolean expired(ItemStack s) {
        if (s == null || !s.hasItemMeta()) return false;
        Long v = s.getItemMeta().getPersistentDataContainer().get(keyExpire, PersistentDataType.LONG);
        return v != null && System.currentTimeMillis() > v;
    }

    private void purge(Inventory inv) {
        if (inv == null) return;
        for (int i = 0; i < inv.getSize(); i++) if (expired(inv.getItem(i))) inv.setItem(i, null);
    }

    private void sweepExpired() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            purge(p.getInventory());
            purge(p.getEnderChest());
        }
        for (World w : Bukkit.getWorlds())
            for (org.bukkit.entity.Item it : w.getEntitiesByClass(org.bukkit.entity.Item.class))
                if (expired(it.getItemStack())) it.remove();
    }

    @EventHandler
    public void onOpen(InventoryOpenEvent e) { purge(e.getInventory()); }

    @EventHandler
    public void onChunkLoad(ChunkLoadEvent e) {
        for (var state : e.getChunk().getTileEntities(false))
            if (state instanceof Container c) purge(c.getInventory());
    }

    // no enchanting the hero elytra
    @EventHandler
    public void onPrepareEnchant(PrepareItemEnchantEvent e) { if (noEnchant(e.getItem())) e.setCancelled(true); }

    @EventHandler
    public void onEnchant(EnchantItemEvent e) { if (noEnchant(e.getItem())) e.setCancelled(true); }

    @EventHandler
    public void onAnvil(PrepareAnvilEvent e) {
        Inventory inv = e.getInventory();
        if (noEnchant(inv.getItem(0)) || noEnchant(inv.getItem(1))) e.setResult(null);
    }

    // --------------------------------------------------------- hero sword

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSwordHit(EntityDamageByEntityEvent e) {
        if (inSweep || e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK) return;
        if (!(e.getDamager() instanceof Player p) || !(e.getEntity() instanceof LivingEntity target)) return;
        if (!isHeroSword(p.getInventory().getItemInMainHand())) return;
        if (cooldowns.getOrDefault(p.getUniqueId(), 1f) < 0.85f) return;   // indicator must be full

        Location tl = target.getLocation();
        boolean air = !p.isOnGround() && !p.isGliding() && !p.isClimbing();
        if (air) {
            // mace smash
            double bonus = Math.min(30, 6 + p.getFallDistance() * 3);
            e.setDamage(e.getDamage() + bonus);
            p.setFallDistance(0);
            world().spawnParticle(Particle.EXPLOSION, tl.clone().add(0, 0.5, 0), 3, 0.3, 0.3, 0.3, 0);
            world().playSound(tl, Sound.ITEM_MACE_SMASH_GROUND, 1.2f, 1f);
            for (Entity n : target.getNearbyEntities(3, 2, 3)) {
                if (n.equals(p) || !(n instanceof Mob)) continue;
                Vector v = n.getLocation().toVector().subtract(tl.toVector()).setY(0);
                if (v.lengthSquared() == 0) continue;
                n.setVelocity(v.normalize().multiply(0.8).setY(0.5));
            }
        }
        // vertical ("stood up") sweep attack
        double sweepDmg = Math.max(4, e.getDamage() * 0.5);
        inSweep = true;
        try {
            for (Entity n : target.getNearbyEntities(1.6, 3.0, 1.6)) {
                if (n.equals(p) || !(n instanceof Enemy) || !(n instanceof LivingEntity le)) continue;
                le.damage(sweepDmg, p);
            }
        } finally {
            inSweep = false;
        }
        for (double dy = -1.5; dy <= 2.5; dy += 0.5)
            world().spawnParticle(Particle.SWEEP_ATTACK, tl.clone().add(0, 1 + dy, 0), 1);
        world().playSound(tl, Sound.ENTITY_PLAYER_ATTACK_SWEEP, 1f, 1f);
    }

    // ------------------------------------------------------- evoker staff

    @EventHandler
    public void onStaff(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player p = e.getPlayer();
        if (!isStaff(p.getInventory().getItemInMainHand())) return;
        e.setCancelled(true);
        if (p.getCooldown(Material.BLAZE_ROD) > 0) return;
        p.setCooldown(Material.BLAZE_ROD, 30);
        World w = p.getWorld();
        w.playSound(p.getLocation(), Sound.ENTITY_EVOKER_PREPARE_ATTACK, 1f, 1f);
        if (p.isSneaking()) {
            // ring of fangs around you
            for (int i = 0; i < 16; i++) {
                double ang = i * Math.PI / 8;
                for (int r = 2; r <= 4; r += 2) {
                    Location l = p.getLocation().add(Math.cos(ang) * r, 0, Math.sin(ang) * r);
                    spawnFang(p, l, r * 2);
                }
            }
        } else {
            // line of fangs in front of you
            Vector dir = p.getLocation().getDirection().setY(0);
            if (dir.lengthSquared() == 0) return;
            dir.normalize();
            for (int i = 1; i <= 12; i++) spawnFang(p, p.getLocation().add(dir.clone().multiply(i * 1.5)), i * 2);
        }
    }

    private void spawnFang(Player owner, Location l, int delay) {
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (owner.isOnline()) l.getWorld().spawn(l, EvokerFangs.class, f -> f.setOwner(owner));
        }, delay);
    }

    // fangs from a player's staff never hurt other players
    @EventHandler(ignoreCancelled = true)
    public void onFangHit(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof EvokerFangs f && f.getOwner() instanceof Player && e.getEntity() instanceof Player)
            e.setCancelled(true);
    }

    private World world() { return world != null ? world : Bukkit.getWorlds().get(0); }
}
