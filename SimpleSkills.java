package com.custom.skills;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.attribute.*;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.*;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;

public class SimpleSkills extends JavaPlugin implements Listener {

    enum Skill {
        SWORD("Sword"), ARCHER("Archer"), DEFENSE("Defense"), FISHING("Fishing");
        final String label;
        Skill(String l) { label = l; }
    }

    static class Data {
        final Map<Skill, Integer> lvl = new EnumMap<>(Skill.class);
        final Map<Skill, Double> xp = new EnumMap<>(Skill.class);
        String name;
        int lvl(Skill s) { return lvl.getOrDefault(s, 1); }
        double xp(Skill s) { return xp.getOrDefault(s, 0.0); }
    }

    private final Map<UUID, Data> players = new HashMap<>();
    private final Map<UUID, Long> swordCd = new HashMap<>();
    private final Map<UUID, Long> defCd = new HashMap<>();
    private final Map<UUID, Long> swordReady = new HashMap<>();
    private final Map<UUID, Double> mana = new HashMap<>();
    private final Map<UUID, Hit> lastHit = new HashMap<>();
    private final Map<UUID, Long> xpBarUntil = new HashMap<>();

    record Hit(UUID player, Skill skill, long time) {
        Hit(UUID player, Skill skill) { this(player, skill, System.currentTimeMillis()); }
    }
    private File dataFile;
    private boolean dirty = false;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "data.yml");
        loadData();
        getServer().getPluginManager().registerEvents(this, this);
        // simpan tiap 1 menit, async, cuma kalau ada perubahan
        getServer().getScheduler().runTaskTimer(this, () -> { if (dirty) saveData(true); }, 1200L, 1200L);
        for (Player p : Bukkit.getOnlinePlayers()) {
            data(p.getUniqueId()).name = p.getName();
            applyAttrs(p);
            mana.putIfAbsent(p.getUniqueId(), maxMana(p));
        }
        // 1 task aja: regen mana + update mana bar tiap detik (ringan)
        getServer().getScheduler().runTaskTimer(this, () -> {
            double regen = getConfig().getDouble("mana.regen-per-second", 0.5);
            boolean bar = getConfig().getBoolean("mana-bar", true);
            long now = System.currentTimeMillis();
            for (Player p : Bukkit.getOnlinePlayers()) {
                double max = maxMana(p);
                double m = Math.min(max, getMana(p) + regen);
                mana.put(p.getUniqueId(), m);
                if (bar && now >= xpBarUntil.getOrDefault(p.getUniqueId(), 0L))
                    p.sendActionBar(Component.text("Mana " + (int) m + "/" + (int) max, NamedTextColor.AQUA));
            }
        }, 20L, 20L);
    }

    @Override
    public void onDisable() {
        // lepas modifier biar ga nempel permanen di player kalau plugin dihapus
        for (Player p : Bukkit.getOnlinePlayers()) clearAttrs(p);
        saveData(false);
    }

    // ---------- mana ----------
    private double maxMana(Player p) {
        double base = getConfig().getDouble("mana.base", 20);
        double max = getConfig().getDouble("mana.max", 100);
        int maxLvl = Math.max(2, getConfig().getInt("max-level", 10));
        int fl = data(p.getUniqueId()).lvl(Skill.FISHING);
        return base + (fl - 1) * (max - base) / (maxLvl - 1);
    }

    private double getMana(Player p) { return mana.getOrDefault(p.getUniqueId(), maxMana(p)); }

    private boolean hasMana(Player p, double cost) { return getMana(p) >= cost; }

    private void useMana(Player p, double cost) { mana.put(p.getUniqueId(), Math.max(0, getMana(p) - cost)); }

    private void noMana(Player p, double cost) {
        p.sendActionBar(Component.text("Mana kurang", NamedTextColor.RED));
    }

    // ---------- data ----------
    private Data data(UUID id) { return players.computeIfAbsent(id, k -> new Data()); }

    private void loadData() {
        if (!dataFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(dataFile);
        int max = getConfig().getInt("max-level", 10);
        for (String u : y.getKeys(false)) {
            UUID id;
            try { id = UUID.fromString(u); } catch (IllegalArgumentException ex) { continue; }
            Data d = new Data();
            d.name = y.getString(u + ".name");
            for (Skill s : Skill.values()) {
                d.lvl.put(s, Math.max(1, Math.min(max, y.getInt(u + "." + s.name() + ".lvl", 1))));
                d.xp.put(s, Math.max(0, y.getDouble(u + "." + s.name() + ".xp", 0)));
            }
            players.put(id, d);
        }
    }

    // snapshot dibuat di main thread, nulis file di async + atomic (anti corrupt)
    private void saveData(boolean async) {
        YamlConfiguration y = new YamlConfiguration();
        players.forEach((id, d) -> {
            if (d.name != null) y.set(id + ".name", d.name);
            for (Skill s : Skill.values()) {
                y.set(id + "." + s.name() + ".lvl", d.lvl(s));
                y.set(id + "." + s.name() + ".xp", d.xp(s));
            }
        });
        String out = y.saveToString();
        dirty = false;
        if (async && isEnabled()) getServer().getScheduler().runTaskAsynchronously(this, () -> write(out));
        else write(out);
    }

    private synchronized void write(String content) {
        try {
            getDataFolder().mkdirs();
            File tmp = new File(dataFile.getPath() + ".tmp");
            Files.writeString(tmp.toPath(), content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp.toPath(), dataFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp.toPath(), dataFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            getLogger().warning("Gagal simpan data: " + ex.getMessage());
        }
    }

    // ---------- xp / level ----------
    // XP dari lvl -> lvl+1, rumus AuraSkills: mult * (levelTujuan - 2)^2 + base
    private double need(int lvl) {
        int target = lvl + 1;
        return getConfig().getDouble("xp-multiplier", 100) * Math.pow(target - 2, 2) + getConfig().getDouble("xp-base", 100);
    }

    private boolean canGainXp(Player p) {
        return p.getGameMode() == GameMode.SURVIVAL || p.getGameMode() == GameMode.ADVENTURE;
    }

    private double pvpMult() { return getConfig().getDouble("xp.pvp-multiplier", 0.25); }

    private void addXp(Player p, Skill s, double amount) {
        Data d = data(p.getUniqueId());
        int max = getConfig().getInt("max-level", 10);
        amount *= getConfig().getDouble("xp-rate." + s.name().toLowerCase(), 1.0);
        if (d.lvl(s) >= max || amount <= 0) return;
        dirty = true;
        double xp = d.xp(s) + amount;
        boolean up = false;
        while (d.lvl(s) < max && xp >= need(d.lvl(s))) {
            xp -= need(d.lvl(s));
            d.lvl.put(s, d.lvl(s) + 1);
            up = true;
            p.sendMessage(Component.text(s.label + " level " + d.lvl(s), NamedTextColor.GOLD));
            p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1f);
            announceUnlock(p, s, d.lvl(s));
        }
        d.xp.put(s, d.lvl(s) >= max ? 0.0 : xp);
        if (up) {
            applyAttrs(p);
            if (allMax(d)) {
                double bonus = getConfig().getDouble("all-max-bonus-health", 10);
                p.sendMessage(Component.text("Semua skill max, darah +" + (int) (bonus / 2) + " heart", NamedTextColor.LIGHT_PURPLE));
            }
        } else {
            xpBarUntil.put(p.getUniqueId(), System.currentTimeMillis() + 3000L);
            String gain = amount == Math.rint(amount) ? String.valueOf((long) amount) : String.format(Locale.US, "%.1f", amount);
            p.sendActionBar(Component.text("+" + gain + " " + s.label + " XP (" + (int) xp + "/" + (int) need(d.lvl(s)) + ")", NamedTextColor.GREEN));
        }
    }

    private void announceUnlock(Player p, Skill s, int lvl) {
        String base = s == Skill.SWORD ? "sword-ability" : s == Skill.DEFENSE ? "defense-ability" : null;
        if (base == null) return;
        if (ability(base, lvl)[0] <= 0 || ability(base, lvl - 1)[0] > 0) return; // cuma pas pertama kebuka
        if (s == Skill.SWORD) {
            p.sendMessage(Component.text("Ability Sword kebuka: right click sword, lalu pukul target", NamedTextColor.RED));
        } else {
            double hearts = getConfig().getDouble("defense-ability.trigger-hearts", 5);
            p.sendMessage(Component.text("Ability Defense kebuka: otomatis pas hati di bawah " + (int) hearts, NamedTextColor.AQUA));
        }
    }

    // ---------- attributes (toughness, luck) ----------
    private Attribute attr(String... keys) {
        for (String k : keys) {
            Attribute a = Registry.ATTRIBUTE.get(NamespacedKey.minecraft(k));
            if (a != null) return a;
        }
        return null;
    }

    private void setMod(Player p, Attribute a, String id, double amount) {
        if (a == null) return;
        AttributeInstance inst = p.getAttribute(a);
        if (inst == null) return;
        NamespacedKey key = new NamespacedKey(this, id);
        boolean keep = false;
        for (AttributeModifier m : new ArrayList<>(inst.getModifiers())) {
            if (!m.getKey().equals(key)) continue;
            if (!keep && Math.abs(m.getAmount() - amount) < 1e-9) keep = true; // sama persis -> biarin
            else inst.removeModifier(m);
        }
        if (!keep && amount > 0) inst.addModifier(new AttributeModifier(key, amount, AttributeModifier.Operation.ADD_NUMBER));
    }

    private void applyAttrs(Player p) {
        Data d = data(p.getUniqueId());
        Attribute tough = attr("armor_toughness", "generic.armor_toughness");
        Attribute luck = attr("luck", "generic.luck");
        var c = getConfig();
        setMod(p, tough, "defense_tough", (d.lvl(Skill.DEFENSE) - 1) * c.getDouble("bonus-per-level.defense-toughness"));
        setMod(p, tough, "archer_tough", (d.lvl(Skill.ARCHER) - 1) * c.getDouble("bonus-per-level.archer-toughness"));
        setMod(p, luck, "fishing_luck", (d.lvl(Skill.FISHING) - 1) * c.getDouble("bonus-per-level.fishing-luck"));
        // semua skill max -> darah permanen nambah
        Attribute hp = attr("max_health", "generic.max_health");
        setMod(p, hp, "all_max_health", allMax(d) ? c.getDouble("all-max-bonus-health", 10) : 0);
    }

    private boolean allMax(Data d) {
        int max = getConfig().getInt("max-level", 10);
        for (Skill sk : Skill.values()) if (d.lvl(sk) < max) return false;
        return true;
    }

    // max health sengaja ga dicabut pas disable (nanti darah player ke-clamp tiap restart)
    private void clearAttrs(Player p) {
        Attribute tough = attr("armor_toughness", "generic.armor_toughness");
        Attribute luck = attr("luck", "generic.luck");
        setMod(p, tough, "defense_tough", 0);
        setMod(p, tough, "archer_tough", 0);
        setMod(p, luck, "fishing_luck", 0);
    }

    // ---------- ability helpers ----------
    private int[] ability(String base, int lvl) {
        int l = Math.min(lvl, getConfig().getInt("max-level", 10));
        int dur = getConfig().getInt(base + "." + l + ".duration", 0);
        int cd = getConfig().getInt(base + "." + l + ".cooldown", 0);
        int cost = getConfig().getInt(base + "." + l + ".cost", 0);
        return new int[]{dur, cd, cost};
    }

    private long left(Map<UUID, Long> m, UUID id) {
        return Math.max(0, (m.getOrDefault(id, 0L) - System.currentTimeMillis() + 999) / 1000);
    }

    private boolean isSword(Player p) {
        return p.getInventory().getItemInMainHand().getType().name().endsWith("_SWORD");
    }

    // efek ga boleh nurunin efek player yang lebih kuat/lebih lama (beacon, potion, turtle master, dll)
    private void giveEffect(Player p, PotionEffectType type, int amp, int ticks) {
        PotionEffect cur = p.getPotionEffect(type);
        if (cur != null) {
            if (cur.getAmplifier() > amp) return;
            if (cur.getAmplifier() == amp && (cur.isInfinite() || cur.getDuration() >= ticks)) return;
        }
        p.addPotionEffect(new PotionEffect(type, ticks, amp));
    }

    private Player attacker(Entity damager) {
        if (damager instanceof Player pl) return pl;
        if (damager instanceof Arrow a && a.getShooter() instanceof Player pl2) return pl2;
        return null;
    }

    // ---------- events ----------
    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Data jd = data(e.getPlayer().getUniqueId());
        if (!e.getPlayer().getName().equals(jd.name)) { jd.name = e.getPlayer().getName(); dirty = true; }
        applyAttrs(e.getPlayer());
        // putIfAbsent: relog ga ngisi ulang mana
        mana.putIfAbsent(e.getPlayer().getUniqueId(), maxMana(e.getPlayer()));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        swordReady.remove(e.getPlayer().getUniqueId());
        xpBarUntil.remove(e.getPlayer().getUniqueId());
    }

    // right click pake sword -> siap, lalu pukul target buat aktif
    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player p = e.getPlayer();
        if (!isSword(p)) return;
        int[] ab = ability("sword-ability", data(p.getUniqueId()).lvl(Skill.SWORD));
        if (ab[0] <= 0) return;
        long cd = left(swordCd, p.getUniqueId());
        if (cd > 0) {
            p.sendActionBar(Component.text("Sword cooldown " + cd + "s", NamedTextColor.RED));
            return;
        }
        double cost = ab[2];
        if (!hasMana(p, cost)) { noMana(p, cost); return; }
        long ms = getConfig().getInt("ready-seconds", 5) * 1000L;
        swordReady.put(p.getUniqueId(), System.currentTimeMillis() + ms);
        p.sendActionBar(Component.text("Sword siap, pukul target", NamedTextColor.YELLOW));
    }

    // bonus damage doang (HIGH). XP + ability di MONITOR biar hit yg dibatalin plugin lain ga dihitung
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHitBonus(EntityDamageByEntityEvent e) {
        if (!(e.getEntity() instanceof LivingEntity target) || target instanceof ArmorStand) return;
        Player p = attacker(e.getDamager());
        if (p == null || p.equals(target)) return;
        Data d = data(p.getUniqueId());
        var c = getConfig();
        if (e.getDamager() instanceof Arrow) {
            e.setDamage(e.getDamage() * (1 + (d.lvl(Skill.ARCHER) - 1) * c.getDouble("bonus-per-level.archer-damage")));
        } else if (isSword(p)) {
            e.setDamage(e.getDamage() * (1 + (d.lvl(Skill.SWORD) - 1) * c.getDouble("bonus-per-level.sword-damage")));
        }
    }

    // catat siapa yang terakhir mukul (XP dikasih pas mob mati) + aktifin ability sword
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHitXp(EntityDamageByEntityEvent e) {
        if (!(e.getEntity() instanceof LivingEntity target) || target instanceof ArmorStand) return;
        Player p = attacker(e.getDamager());
        if (p == null || p.equals(target) || e.getFinalDamage() <= 0) return;

        boolean bow = e.getDamager() instanceof Arrow;
        if (bow || isSword(p)) {
            if (lastHit.size() > 2000)
                lastHit.values().removeIf(h -> System.currentTimeMillis() - h.time() > 10_000);
            lastHit.put(target.getUniqueId(), new Hit(p.getUniqueId(), bow ? Skill.ARCHER : Skill.SWORD));
        }
        if (bow || !isSword(p)) return;

        // aktifin ability kalau lagi "siap"
        UUID id = p.getUniqueId();
        Data d = data(id);
        if (swordReady.getOrDefault(id, 0L) > System.currentTimeMillis() && left(swordCd, id) == 0) {
            int[] ab = ability("sword-ability", d.lvl(Skill.SWORD));
            double cost = ab[2];
            if (ab[0] > 0 && !hasMana(p, cost)) { swordReady.remove(id); noMana(p, cost); }
            else if (ab[0] > 0) {
                useMana(p, cost);
                swordReady.remove(id);
                swordCd.put(id, System.currentTimeMillis() + ab[1] * 1000L);
                giveEffect(p, PotionEffectType.STRENGTH, 1, ab[0] * 20);
                p.sendMessage(Component.text("Strength II " + ab[0] + " detik", NamedTextColor.RED));
            }
        }
    }

    // XP sword/archer: fixed per kill, tiap mob beda (mob-xp di config)
    @EventHandler(priority = EventPriority.MONITOR)
    public void onKill(EntityDeathEvent e) {
        LivingEntity dead = e.getEntity();
        Hit h = lastHit.remove(dead.getUniqueId());
        if (h == null || System.currentTimeMillis() - h.time() > 5000) return;
        Player p = dead.getKiller();
        if (p == null || !p.getUniqueId().equals(h.player()) || !canGainXp(p)) return;
        if (dead instanceof Tameable t && p.equals(t.getOwner())) return; // pet sendiri

        var c = getConfig();
        double xp;
        if (dead instanceof Player) {
            xp = c.getDouble("mob-xp.PLAYER", 50) * pvpMult();
        } else {
            xp = c.getDouble("mob-xp." + dead.getType().name(), c.getDouble("mob-xp.DEFAULT", 1.0));
            if (dead.fromMobSpawner()) xp *= c.getDouble("xp.spawner-multiplier", 0.5);
        }
        addXp(p, h.skill(), xp);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamaged(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        Data d = data(p.getUniqueId());
        double dmg = e.getFinalDamage();
        if (dmg <= 0) return;

        // XP defense: per damage asli (sebelum armor) dari mob/player lain, harus selamat, bukan fall/cactus/TNT sendiri
        if (e instanceof EntityDamageByEntityEvent be && canGainXp(p) && p.getHealth() - dmg > 0) {
            Entity src = be.getDamager();
            if (src instanceof Projectile pr && pr.getShooter() instanceof Entity sh) src = sh;
            if (src instanceof LivingEntity && !src.equals(p)) {
                double rate = src instanceof Player
                        ? getConfig().getDouble("xp.defense-player", 2.0) * pvpMult()
                        : getConfig().getDouble("xp.defense-mob", 1.0);
                addXp(p, Skill.DEFENSE, Math.min(e.getDamage(), 20) * rate);
            }
        }

        int[] ab = ability("defense-ability", d.lvl(Skill.DEFENSE));
        if (ab[0] <= 0) return;
        double threshold = getConfig().getDouble("defense-ability.trigger-hearts", 5) * 2;
        double after = p.getHealth() - dmg;
        double cost = ab[2];
        if (after > 0 && after < threshold && left(defCd, p.getUniqueId()) == 0 && hasMana(p, cost)) {
            useMana(p, cost);
            defCd.put(p.getUniqueId(), System.currentTimeMillis() + ab[1] * 1000L);
            giveEffect(p, PotionEffectType.RESISTANCE, 1, ab[0] * 20);
            p.sendMessage(Component.text("Resistance II " + ab[0] + " detik", NamedTextColor.AQUA));
        }
    }

    @EventHandler
    public void onFish(PlayerFishEvent e) {
        if (e.getState() != PlayerFishEvent.State.CAUGHT_FISH) return;
        Player p = e.getPlayer();
        if (!canGainXp(p) || !(e.getCaught() instanceof Item it)) return;
        ItemStack st = it.getItemStack();
        String key = switch (st.getType()) {
            case COD -> "COD";
            case SALMON -> "SALMON";
            case PUFFERFISH -> "PUFFERFISH";
            case TROPICAL_FISH -> "TROPICAL_FISH";
            case ENCHANTED_BOOK, NAME_TAG, SADDLE, NAUTILUS_SHELL, BOW -> "TREASURE";
            case FISHING_ROD -> (st.getItemMeta() != null && st.getItemMeta().hasEnchants()) ? "TREASURE" : "JUNK";
            default -> "JUNK";
        };
        addXp(p, Skill.FISHING, getConfig().getDouble("fishing-xp." + key, 0));
    }

    // petir visual pas player mati (ga ada damage/api)
    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent e) {
        var c = getConfig();
        if (!c.getBoolean("death-lightning.enabled", true)) return;
        Player dead = e.getEntity();
        if (c.getBoolean("death-lightning.pvp-only", true) && dead.getKiller() == null) return;
        dead.getWorld().strikeLightningEffect(dead.getLocation());
    }

    // ---------- command ----------
    private final Map<String, List<String>> topCache = new HashMap<>();
    private long topCacheTime = 0;

    private UUID resolve(String name) {
        Player on = Bukkit.getPlayerExact(name);
        if (on != null) return on.getUniqueId();
        OfflinePlayer off = Bukkit.getOfflinePlayerIfCached(name);
        return off == null ? null : off.getUniqueId();
    }

    private void setLevel(UUID id, Skill sk, int lv) {
        Data d = data(id);
        d.lvl.put(sk, lv);
        d.xp.put(sk, 0.0);
        dirty = true;
    }

    private void refresh(UUID id) {
        Player t = Bukkit.getPlayer(id);
        if (t != null) applyAttrs(t);
    }

    private int totalLvl(Data d) { int t = 0; for (Skill k : Skill.values()) t += d.lvl(k); return t; }

    private double totalXp(Data d) { double t = 0; for (Skill k : Skill.values()) t += d.xp(k); return t; }

    private List<String> buildTop(Skill sk) {
        List<Map.Entry<UUID, Data>> list = new ArrayList<>();
        for (Map.Entry<UUID, Data> en : players.entrySet()) {
            Data d = en.getValue();
            boolean active = false;
            for (Skill k : Skill.values()) if (d.lvl(k) > 1 || d.xp(k) > 0) { active = true; break; }
            if (active) list.add(en);
        }
        list.sort((x, y) -> {
            Data a = x.getValue(), b = y.getValue();
            if (sk == null) {
                int c = Integer.compare(totalLvl(b), totalLvl(a));
                return c != 0 ? c : Double.compare(totalXp(b), totalXp(a));
            }
            int c = Integer.compare(b.lvl(sk), a.lvl(sk));
            return c != 0 ? c : Double.compare(b.xp(sk), a.xp(sk));
        });
        List<String> out = new ArrayList<>();
        for (int i = 0; i < Math.min(10, list.size()); i++) {
            Data d = list.get(i).getValue();
            String name = d.name != null ? d.name : "???";
            String val = sk == null ? "Total Lv." + totalLvl(d) : "Lv." + d.lvl(sk);
            out.add((i + 1) + ". " + name + " — " + val);
        }
        return out;
    }

    private void sendTop(CommandSender s, String arg) {
        Skill sk = null;
        if (arg != null) {
            try { sk = Skill.valueOf(arg.toUpperCase()); }
            catch (IllegalArgumentException ex) {
                s.sendMessage(Component.text("/skilltop [sword|archer|defense|fishing]", NamedTextColor.RED));
                return;
            }
        }
        // cache 30 detik biar spam command ga bebanin server
        if (System.currentTimeMillis() - topCacheTime > 30_000) { topCache.clear(); topCacheTime = System.currentTimeMillis(); }
        final Skill fsk = sk;
        List<String> lines = topCache.computeIfAbsent(sk == null ? "ALL" : sk.name(), k -> buildTop(fsk));
        s.sendMessage(Component.text("Top 10 " + (sk == null ? "Semua Skill" : sk.label), NamedTextColor.GOLD));
        if (lines.isEmpty()) s.sendMessage(Component.text("Belum ada data", NamedTextColor.GRAY));
        for (String l : lines) s.sendMessage(Component.text(l, NamedTextColor.YELLOW));
    }

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (cmd.getName().equalsIgnoreCase("skilltop")) { sendTop(s, a.length > 0 ? a[0] : null); return true; }

        if (a.length >= 1) {
            String sub = a[0].toLowerCase();
            if (sub.equals("top")) { sendTop(s, a.length > 1 ? a[1] : null); return true; }
            if (sub.equals("reload") || sub.equals("set") || sub.equals("setallmax")) {
                if (!s.hasPermission("simpleskills.admin")) {
                    s.sendMessage(Component.text("Ga ada izin", NamedTextColor.RED));
                    return true;
                }
                int max = getConfig().getInt("max-level", 10);
                if (sub.equals("reload")) {
                    reloadConfig();
                    for (Player p : Bukkit.getOnlinePlayers()) applyAttrs(p);
                    s.sendMessage("Config di-reload");
                } else if (sub.equals("setallmax")) {
                    if (a.length != 2) { s.sendMessage("/skills setallmax <player>"); return true; }
                    UUID id = resolve(a[1]);
                    if (id == null) { s.sendMessage("Player ga ketemu"); return true; }
                    for (Skill sk : Skill.values()) setLevel(id, sk, max);
                    refresh(id);
                    s.sendMessage(a[1] + " semua skill -> lvl " + max);
                } else {
                    if (a.length != 4) { s.sendMessage("/skills set <player> <sword|archer|defense|fishing|all> <lvl>"); return true; }
                    UUID id = resolve(a[1]);
                    if (id == null) { s.sendMessage("Player ga ketemu"); return true; }
                    try {
                        int lv = Math.max(1, Math.min(max, Integer.parseInt(a[3])));
                        if (a[2].equalsIgnoreCase("all")) for (Skill sk : Skill.values()) setLevel(id, sk, lv);
                        else setLevel(id, Skill.valueOf(a[2].toUpperCase()), lv);
                        refresh(id);
                        s.sendMessage(a[1] + " " + a[2] + " -> lvl " + lv);
                    } catch (IllegalArgumentException ex) {
                        s.sendMessage("/skills set <player> <sword|archer|defense|fishing|all> <lvl>");
                    }
                }
                return true;
            }
        }

        if (!(s instanceof Player p)) return true;
        Data d = data(p.getUniqueId());
        p.sendMessage(Component.text("Mana " + (int) getMana(p) + "/" + (int) maxMana(p), NamedTextColor.AQUA));
        for (Skill sk : Skill.values()) {
            int max = getConfig().getInt("max-level", 10);
            String prog = d.lvl(sk) >= max ? "MAX" : (int) d.xp(sk) + "/" + (int) need(d.lvl(sk));
            p.sendMessage(Component.text(sk.label + " Lv." + d.lvl(sk) + "  (" + prog + ")", NamedTextColor.YELLOW));
        }
        if (allMax(d)) p.sendMessage(Component.text("Semua skill max, darah +"
                + (int) (getConfig().getDouble("all-max-bonus-health", 10) / 2) + " heart", NamedTextColor.LIGHT_PURPLE));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String alias, String[] a) {
        List<String> opts = new ArrayList<>();
        List<String> skillNames = new ArrayList<>();
        for (Skill k : Skill.values()) skillNames.add(k.name().toLowerCase());
        boolean admin = s.hasPermission("simpleskills.admin");
        if (cmd.getName().equalsIgnoreCase("skilltop")) {
            if (a.length == 1) opts.addAll(skillNames);
        } else if (a.length == 1) {
            opts.add("top");
            if (admin) opts.addAll(List.of("set", "setallmax", "reload"));
        } else if (a.length == 2 && a[0].equalsIgnoreCase("top")) {
            opts.addAll(skillNames);
        } else if (admin && a.length == 2 && (a[0].equalsIgnoreCase("set") || a[0].equalsIgnoreCase("setallmax"))) {
            for (Player p : Bukkit.getOnlinePlayers()) opts.add(p.getName());
        } else if (admin && a.length == 3 && a[0].equalsIgnoreCase("set")) {
            opts.addAll(skillNames);
            opts.add("all");
        }
        String last = a.length == 0 ? "" : a[a.length - 1].toLowerCase();
        List<String> out = new ArrayList<>();
        for (String o : opts) if (o.toLowerCase().startsWith(last)) out.add(o);
        return out;
    }
}
