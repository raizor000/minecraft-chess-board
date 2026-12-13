package ua.raizor.boardgames;

import com.sun.net.httpserver.HttpServer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class Boardgames extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {
    private final Map<String, Table> tables = new LinkedHashMap<String, Table>();
    private NamespacedKey owner;
    private NamespacedKey cell;
    private HttpServer http;
    private ExecutorService httpPool;
    private byte[] pack;
    private byte[] hash;
    private final UUID packId = UUID.nameUUIDFromBytes("boardgames-v1".getBytes(StandardCharsets.UTF_8));
    private final Set<Chunk> tickets = new HashSet<Chunk>();

    @Override
    public void onEnable() {
        this.saveDefaultConfig();
        this.owner = new NamespacedKey((Plugin) this, "board");
        this.cell = new NamespacedKey((Plugin) this, "cell");
        try (InputStream in = Objects.requireNonNull(this.getResource("boardgames.zip"))) {
            this.pack = in.readAllBytes();
            this.hash = MessageDigest.getInstance("SHA-1").digest(this.pack);
            Files.write(this.getDataFolder().toPath().resolve("boardgames.zip"), this.pack, new OpenOption[0]);
            if (this.getConfig().getBoolean("pack-server", true)) {
                this.http = HttpServer.create(new InetSocketAddress(this.getConfig().getString("pack-bind", "0.0.0.0"), this.getConfig().getInt("pack-port", 8123)), 16);
                this.http.createContext("/boardgames.zip", exchange -> {
                    try {
                        if (!exchange.getRequestURI().getPath().equals("/boardgames.zip")) {
                            exchange.sendResponseHeaders(404, -1L);
                            return;
                        }
                        if (!exchange.getRequestMethod().equals("GET")) {
                            exchange.sendResponseHeaders(405, -1L);
                            return;
                        }
                        exchange.getResponseHeaders().set("Content-Type", "application/zip");
                        exchange.sendResponseHeaders(200, this.pack.length);
                        exchange.getResponseBody().write(this.pack);
                    } finally {
                        exchange.close();
                    }
                });
                this.httpPool = Executors.newFixedThreadPool(2, r -> {
                    Thread t = new Thread(r, "boardgames-pack-http");
                    t.setDaemon(true);
                    return t;
                });
                this.http.setExecutor(this.httpPool);
                this.http.start();
            }
        } catch (Exception e) {
            this.getLogger().severe("Не удалось запустить ресурспак: " + String.valueOf(e));
            this.getServer().getPluginManager().disablePlugin((Plugin) this);
            return;
        }
        Bukkit.getPluginManager().registerEvents((Listener) this, (Plugin) this);
        Objects.requireNonNull(this.getCommand("board")).setExecutor((CommandExecutor) this);
        Objects.requireNonNull(this.getCommand("board")).setTabCompleter((TabCompleter) this);
        YamlConfiguration data = YamlConfiguration.loadConfiguration((File) new File(this.getDataFolder(), "boards.yml"));
        for (String id : data.getKeys(false)) {
            Location loc = data.getLocation(id + ".location");
            if (loc == null || loc.getWorld() == null) {
                this.getLogger().warning("Пропущена доска " + id + ": мир не загружен");
                continue;
            }
            try {
                Table t = new Table(id, loc, Game.Kind.valueOf(data.getString(id + ".kind")));
                this.tables.put(id, t);
                this.render(t);
            } catch (IllegalArgumentException e) {
                this.getLogger().warning("Ошибка доски " + id);
            }
        }
        if (!this.configured()) {
            this.getLogger().warning("Укажите pack-url в config.yml, чтобы игроки получали модели фигур.");
        }
        Bukkit.getOnlinePlayers().forEach(this::sendPack);
    }

    @Override
    public void onDisable() {
        for (Table t : this.tables.values()) {
            t.entities.forEach(Entity::remove);
        }
        for (Chunk c : this.tickets) {
            c.removePluginChunkTicket((Plugin) this);
        }
        this.tickets.clear();
        if (this.http != null) {
            this.http.stop(0);
        }
        if (this.httpPool != null) {
            this.httpPool.shutdownNow();
        }
    }

    private String packUrl() {
        String s = this.getConfig().getString("pack-url", "");
        if ((s.startsWith("http://") || s.startsWith("https://")) && !s.contains("YOUR_SERVER_IP")) {
            return s;
        }
        if (this.getConfig().getBoolean("pack-server", true)) {
            return "http://127.0.0.1:" + this.getConfig().getInt("pack-port", 8123) + "/boardgames.zip";
        }
        return null;
    }

    private boolean configured() {
        return this.packUrl() != null;
    }

    private void sendPack(Player p) {
        String url = this.packUrl();
        if (url != null) {
            p.setResourcePack(this.packId, url, this.hash, (Component) Component.text((String) "Модели шахмат и шашек"), this.getConfig().getBoolean("pack-required", true));
        }
    }

    @EventHandler
    public void join(PlayerJoinEvent e) {
        Bukkit.getScheduler().runTaskLater((Plugin) this, () -> {
            if (e.getPlayer().isOnline()) {
                this.sendPack(e.getPlayer());
            }
        }, 20L);
    }

    @EventHandler
    public void quit(PlayerQuitEvent e) {
        Table t = this.playing(e.getPlayer());
        if (t != null) {
            t.say(e.getPlayer().getName() + " вышел. Партия завершена.");
            t.reset();
        }
    }

    @EventHandler
    public void packStatus(PlayerResourcePackStatusEvent e) {
        if (!e.getID().equals(this.packId)) {
            return;
        }
        if (e.getStatus().name().startsWith("FAILED") || e.getStatus() == PlayerResourcePackStatusEvent.Status.DECLINED) {
            e.getPlayer().sendMessage("§cРесурспак не загружен. Проверьте разрешение серверных ресурспаков; администратору — доступность pack-url.");
        }
    }

    private Table playing(Player p) {
        return this.tables.values().stream().filter(t -> t.has(p.getUniqueId())).findFirst().orElse(null);
    }

    private void saveBoards() {
        YamlConfiguration y = new YamlConfiguration();
        for (Table t : this.tables.values()) {
            y.set(t.id + ".location", t.base);
            y.set(t.id + ".kind", t.kind.name());
        }
        try {
            y.save(new File(this.getDataFolder(), "boards.yml"));
        } catch (IOException e) {
            throw new IllegalArgumentException("Не удалось сохранить доски: " + e.getMessage(), e);
        }
    }

    private void tag(Entity e, Table t, int i) {
        e.setPersistent(false);
        e.getPersistentDataContainer().set(this.owner, PersistentDataType.STRING, t.id);
        e.getPersistentDataContainer().set(this.cell, PersistentDataType.INTEGER, i);
        t.entities.add(e);
    }

    private static final double S = 2.0;

    private ItemStack pieceStack(Table t, int piece) {
        ItemStack stack = new ItemStack(piece > 0 ? Material.QUARTZ : Material.COAL);
        ItemMeta meta = stack.getItemMeta();
        String type;
        if (t.kind == Game.Kind.CHECKERS) {
            type = Math.abs(piece) == 2 ? "checker_king" : "checker";
        } else {
            type = switch (Math.abs(piece)) {
                case 1 -> "pawn";
                case 2 -> "knight";
                case 3 -> "bishop";
                case 4 -> "rook";
                case 5 -> "queen";
                default -> "king";
            };
        }
        meta.setItemModel(new NamespacedKey("boardgames", (piece > 0 ? "white_" : "black_") + type));
        stack.setItemMeta(meta);
        return stack;
    }

    private void render(Table t) {
        t.clearEntities();
        if (t.base.getWorld() == null) {
            this.getLogger().warning("Мир для доски " + t.id + " не загружен, рендер пропущен");
            return;
        }
        for (int i = 0; i < 64; i++) {
            Location l = t.base.clone().add((i % 8) * S, 0.0, (i / 8) * S);
            Chunk c = l.getChunk();
            if (this.tickets.add(c)) {
                c.addPluginChunkTicket((Plugin) this);
            }
            BlockDisplay tile = (BlockDisplay) l.getWorld().spawn(l, BlockDisplay.class);
            this.tag((Entity) tile, t, i);
            tile.setTransformation(new Transformation(new Vector3f(), new Quaternionf(), new Vector3f((float) S, 0.12f, (float) S), new Quaternionf()));
            t.tiles[i] = tile;

            Interaction hit = (Interaction) l.getWorld().spawn(l.clone().add(S / 2.0, 0.12, S / 2.0), Interaction.class);
            hit.setInteractionWidth((float) S);
            hit.setInteractionHeight((float) (S * 0.9));
            hit.setResponsive(true);
            this.tag((Entity) hit, t, i);
            t.hits[i] = hit;
        }
        TextDisplay label = (TextDisplay) t.base.getWorld().spawn(t.base.clone().add(4.0 * S, 1.0 * S, -0.7 * S), TextDisplay.class);
        this.tag((Entity) label, t, -1);
        label.setBillboard(Display.Billboard.CENTER);
        t.label = label;
        this.refresh(t);
    }

    private void refresh(Table t) {
        if (t.base.getWorld() == null) return;
        if (t.tiles[0] == null || t.tiles[0].isDead()) {
            this.render(t);
            return;
        }
        HashSet<Integer> targets = new HashSet<Integer>();
        if (t.selected >= 0) {
            for (Game.Move m : t.game.legal()) {
                if (m.from() != t.selected) continue;
                targets.add(m.to());
            }
        }
        for (int i = 0; i < 64; i++) {
            BlockDisplay tile = t.tiles[i];
            if (tile == null || tile.isDead()) {
                this.render(t);
                return;
            }
            tile.setBlock((i == t.selected ? Material.GOLD_BLOCK : (targets.contains(i) ? Material.LIME_CONCRETE : ((i % 8 + i / 8) % 2 == 0 ? Material.GRAY_CONCRETE : Material.SMOOTH_QUARTZ))).createBlockData());

            int piece = t.game.board[i];
            ItemDisplay item = t.pieces[i];
            if (piece == 0) {
                if (item != null && !item.isDead()) {
                    item.remove();
                    t.entities.remove(item);
                }
                t.pieces[i] = null;
            } else {
                if (item == null || item.isDead()) {
                    Location l = t.base.clone().add((i % 8) * S + S / 2.0, 0.12 + 0.5 * S, (i / 8) * S + S / 2.0);
                    item = (ItemDisplay) l.getWorld().spawn(l, ItemDisplay.class);
                    this.tag((Entity) item, t, i);
                    item.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
                    item.setTransformation(new Transformation(new Vector3f(), new Quaternionf(), new Vector3f((float) S, (float) S, (float) S), new Quaternionf()));
                    t.pieces[i] = item;
                }
                item.setItemStack(this.pieceStack(t, piece));
            }
        }
        if (t.label != null && !t.label.isDead()) {
            t.label.text((Component) Component.text((String) (t.id + " • " + (t.kind == Game.Kind.CHESS ? "Шахматы" : "Русские шашки") + "\n" + (t.white == null || t.black == null ? "/board join " + t.id : "Ход: " + (t.game.turn == 1 ? "белые" : "чёрные")) + "\na1 → h1 | a8 — дальний ряд")));
        }
        this.onBoardChanged(t);
    }

    @EventHandler
    public void click(PlayerInteractEntityEvent e) {
        String id = (String) e.getRightClicked().getPersistentDataContainer().get(this.owner, PersistentDataType.STRING);
        if (id == null) {
            return;
        }
        e.setCancelled(true);
        if (e.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Integer square = (Integer) e.getRightClicked().getPersistentDataContainer().get(this.cell, PersistentDataType.INTEGER);
        Table t = this.tables.get(id);
        if (t == null || square == null || square < 0) {
            return;
        }
        Player p = e.getPlayer();
        if (!t.has(p.getUniqueId())) {
            p.sendMessage("§eПрисоединиться: /board join " + id);
            return;
        }
        try {
            this.requireTurn(t, p);
            if (t.game.board[square] * t.game.turn > 0 && t.game.forced < 0) {
                t.selected = square;
                this.refresh(t);
            } else if (t.selected >= 0) {
                this.move(t, p, t.selected, square, 5);
            }
        } catch (IllegalArgumentException ex) {
            p.sendMessage("§c" + ex.getMessage());
        }
    }

    private void requireTurn(Table t, Player p) {
        if (t.white == null || t.black == null) {
            throw new IllegalArgumentException("Ждём второго игрока: /board join " + t.id);
        }
        if (!p.getUniqueId().equals(t.game.turn == 1 ? t.white : t.black)) {
            throw new IllegalArgumentException("Сейчас ход соперника");
        }
    }

    private void move(Table t, Player p, int from, int to, int promotion) {
        this.requireTurn(t, p);
        Game.Move m = t.game.legal().stream().filter(v -> v.from() == from && v.to() == to && (v.promotion() == 0 || v.promotion() == promotion)).findFirst().orElseThrow(() -> new IllegalArgumentException(t.kind == Game.Kind.CHECKERS ? "Недопустимый ход. В шашках взятие обязательно." : "Недопустимый ход."));
        t.game.play(m);
        t.drawOffer = null;
        t.selected = t.game.forced;
        t.lastFrom = from;
        t.lastTo = to;
        t.say(p.getName() + ": " + Game.name(from) + " → " + Game.name(to));
        String result = t.game.result();
        if (result != null) {
            t.say(result);
            t.reset();
        } else {
            if (t.kind == Game.Kind.CHESS && t.game.check(t.game.turn)) {
                t.say("Шах!");
            }
            this.refresh(t);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("Команда для игрока");
            return true;
        }
        try {
            if (args.length == 0) {
                p.sendMessage("§6/board list | join <доска> | solo <доска> | leave | invite <игрок> | move <a2> <a4> [q/r/b/n] | draw | pack\n§7Администратор: create <имя> <chess/checkers>, remove <имя>");
                return true;
            }
            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "list" -> {
                    for (Table t : this.tables.values()) {
                        p.sendMessage("§e" + t.id + " §f" + t.kind + " " + ((t.white == null ? 0 : 1) + (t.black == null ? 0 : 1)) + "/2");
                    }
                    return true;
                }
                case "pack" -> {
                    if (!this.configured()) {
                        throw new IllegalArgumentException("Администратор должен указать pack-url в config.yml");
                    }
                    this.sendPack(p);
                    return true;
                }
                case "create" -> {
                    this.admin(p);
                    if (args.length != 3 || !args[1].matches("[a-zA-Z0-9_-]{1,24}")) {
                        throw new IllegalArgumentException("/board create <имя> <chess/checkers>");
                    }
                    String id = args[1].toLowerCase(Locale.ROOT);
                    if (this.tables.containsKey(id)) {
                        throw new IllegalArgumentException("Имя занято");
                    }
                    Game.Kind kind = switch (args[2].toLowerCase(Locale.ROOT)) {
                        case "chess" -> Game.Kind.CHESS;
                        case "checkers" -> Game.Kind.CHECKERS;
                        default -> throw new IllegalArgumentException("Выберите chess или checkers");
                    };
                    Location base = p.getLocation().getBlock().getLocation();
                    base.setYaw(0.0f);
                    base.setPitch(0.0f);
                    for (Table other : this.tables.values()) {
                        if (other.base.getWorld().equals(base.getWorld()) && Math.abs(other.base.getX() - base.getX()) < 17.0 && Math.abs(other.base.getZ() - base.getZ()) < 17.0 && Math.abs(other.base.getY() - base.getY()) < 4.0) {
                            throw new IllegalArgumentException("Слишком близко к другой доске");
                        }
                    }
                    Table t = new Table(id, base, kind);
                    this.tables.put(id, t);
                    this.saveBoards();
                    this.render(t);
                    p.sendMessage("§aДоска создана от вашей позиции в направлениях +X, +Z (16x16 блоков). /board join " + id);
                    return true;
                }
                case "remove" -> {
                    this.admin(p);
                    Table t = this.table(args);
                    t.say("Доска удалена администратором");
                    t.entities.forEach(Entity::remove);
                    this.tables.remove(t.id);
                    this.saveBoards();
                    this.releaseTickets();
                    return true;
                }
                case "join" -> {
                    if (this.playing(p) != null) {
                        throw new IllegalArgumentException("Сначала /board leave");
                    }
                    Table t = this.table(args);
                    if (t.white == null) {
                        t.white = p.getUniqueId();
                    } else if (t.black == null) {
                        t.black = p.getUniqueId();
                    } else {
                        throw new IllegalArgumentException("Доска занята");
                    }
                    t.say(p.getName() + " играет за " + (p.getUniqueId().equals(t.white) ? "белых" : "чёрных"));
                    this.refresh(t);
                    return true;
                }
                case "solo" -> {
                    if (this.playing(p) != null) {
                        throw new IllegalArgumentException("Сначала /board leave");
                    }
                    Table t = this.table(args);
                    if (t.white != null || t.black != null) {
                        throw new IllegalArgumentException("Доска уже занята (для solo нужна свободная доска)");
                    }
                    t.white = p.getUniqueId();
                    t.black = p.getUniqueId();
                    t.say(p.getName() + " тестирует доску (управляет белыми и чёрными)");
                    this.refresh(t);
                    return true;
                }
                case "leave" -> {
                    Table t = this.current(p);
                    t.say(p.getName() + " сдался / покинул доску");
                    t.reset();
                    return true;
                }
                case "invite" -> {
                    Table t = this.current(p);
                    if (args.length != 2) {
                        throw new IllegalArgumentException("/board invite <игрок>");
                    }
                    Player target = Bukkit.getPlayerExact((String) args[1]);
                    if (target == null) {
                        throw new IllegalArgumentException("Игрок не в сети");
                    }
                    target.sendMessage(Component.text((String) (p.getName() + " приглашает сыграть: /board join " + t.id)).clickEvent(ClickEvent.runCommand((String) ("/board join " + t.id))));
                    p.sendMessage("§aПриглашение отправлено");
                    return true;
                }
                case "move" -> {
                    Table t = this.current(p);
                    if (args.length < 3 || args.length > 4) {
                        throw new IllegalArgumentException("/board move a2 a4 [q/r/b/n]");
                    }
                    int promo = 5;
                    if (args.length == 4) {
                        promo = switch (args[3].toLowerCase(Locale.ROOT)) {
                            case "q" -> 5;
                            case "r" -> 4;
                            case "b" -> 3;
                            case "n" -> 2;
                            default -> throw new IllegalArgumentException("Превращение: q/r/b/n");
                        };
                    }
                    this.move(t, p, Game.square(args[1]), Game.square(args[2]), promo);
                    return true;
                }
                case "draw" -> {
                    Table t = this.current(p);
                    if (t.white == null || t.black == null) {
                        throw new IllegalArgumentException("Партия ещё не началась");
                    }
                    if (t.white.equals(t.black) || (t.drawOffer != null && !t.drawOffer.equals(p.getUniqueId()))) {
                        t.say("Ничья по соглашению");
                        t.reset();
                        return true;
                    }
                    t.drawOffer = p.getUniqueId();
                    t.say("Предложена ничья. Соперник может принять: /board draw");
                    return true;
                }
                default -> throw new IllegalArgumentException("Справка: /board");
            }
        } catch (IllegalArgumentException ex) {
            p.sendMessage("§c" + ex.getMessage());
        } catch (RuntimeException ex) {
            this.getLogger().warning("Ошибка команды /board: " + ex.getMessage());
            p.sendMessage("§cВнутренняя ошибка: " + ex.getMessage());
        }
        return true;
    }

    private void releaseTickets() {
        HashSet<Chunk> used = new HashSet<Chunk>();
        for (Table t : this.tables.values()) {
            for (Entity e : t.entities) {
                used.add(e.getLocation().getChunk());
            }
        }
        this.tickets.removeIf(c -> {
            if (used.contains(c)) {
                return false;
            }
            c.removePluginChunkTicket((Plugin) this);
            return true;
        });
    }

    private void admin(Player p) {
        if (!p.hasPermission("boardgames.admin")) {
            throw new IllegalArgumentException("Нужны права boardgames.admin");
        }
    }

    private Table table(String[] a) {
        if (a.length < 2) {
            throw new IllegalArgumentException("Укажите имя доски");
        }
        Table t = this.tables.get(a[1].toLowerCase(Locale.ROOT));
        if (t == null) {
            throw new IllegalArgumentException("Доска не найдена");
        }
        return t;
    }

    private Table current(Player p) {
        Table t = this.playing(p);
        if (t == null) {
            throw new IllegalArgumentException("Сначала /board join <доска>");
        }
        return t;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String alias, String[] a) {
        String sub = a.length > 0 ? a[0].toLowerCase(Locale.ROOT) : "";
        List<String> options = a.length == 1 ? List.of("list", "join", "solo", "leave", "invite", "move", "draw", "pack", "create", "remove")
                : (a.length == 2 && (sub.equals("join") || sub.equals("solo") || sub.equals("remove")) ? new ArrayList<String>(this.tables.keySet())
                : (a.length == 2 && sub.equals("invite") ? Bukkit.getOnlinePlayers().stream().map(Player::getName).toList()
                : (a.length == 3 && sub.equals("create") ? List.of("chess", "checkers")
                : (a.length == 5 && sub.equals("move") ? List.of("q", "r", "b", "n") : List.of()))));
        String prefix = a[a.length - 1].toLowerCase(Locale.ROOT);
        return options.stream().filter(v -> v.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }

    public Table getTable(String id) {
        return this.tables.get(id == null ? null : id.toLowerCase(Locale.ROOT));
    }

    public Map<String, Table> getTables() {
        return java.util.Collections.unmodifiableMap(this.tables);
    }

    public String boardStateJson(Table t) {
        StringBuilder sb = new StringBuilder();
        sb.append('{');
        sb.append("\"id\":\"").append(json(t.id)).append('"');
        sb.append(",\"kind\":\"").append(t.kind.name()).append('"');
        sb.append(",\"turn\":").append(t.game.turn);
        sb.append(",\"white\":").append(t.white == null ? "null" : "\"" + t.white + "\"");
        sb.append(",\"black\":").append(t.black == null ? "null" : "\"" + t.black + "\"");
        sb.append(",\"selected\":").append(t.selected);
        sb.append(",\"forced\":").append(t.game.forced);
        String result = t.game.result();
        sb.append(",\"result\":").append(result == null ? "null" : "\"" + json(result) + "\"");
        sb.append(",\"board\":[");
        for (int i = 0; i < 64; i++) {
            if (i > 0) sb.append(',');
            sb.append(t.game.board[i]);
        }
        sb.append(']');
        sb.append(",\"pieces\":{");
        boolean first = true;
        for (int i = 0; i < 64; i++) {
            int piece = t.game.board[i];
            if (piece == 0) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(Game.name(i)).append("\":\"").append(pieceName(t.kind, piece)).append('"');
        }
        sb.append("}}");
        return sb.toString();
    }

    public String allBoardsStateJson() {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        boolean first = true;
        for (Table t : this.tables.values()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(boardStateJson(t));
        }
        sb.append(']');
        return sb.toString();
    }

    public String boardStateJson(String tableId) {
        Table t = getTable(tableId);
        return t == null ? null : boardStateJson(t);
    }

    protected void onBoardChanged(Table t) {
        // Hook for future API sync: send boardStateJson(t) to external service.
        if (this.getConfig().getBoolean("api-enabled", false)) {
            this.pushBoardState(t);
        }
    }

    private volatile java.net.http.HttpClient apiClient;

    private java.net.http.HttpClient apiClient() {
        if (this.apiClient == null) {
            this.apiClient = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(5))
                    .build();
        }
        return this.apiClient;
    }

    private void pushBoardState(Table t) {
        String base = this.getConfig().getString("api-url", "");
        if (base == null || base.isBlank()) return;
        String normalized = base.replaceAll("/+$", "");
        String url;
        if (normalized.endsWith("/api/chess/public/position")) {
            url = normalized;
        } else if (normalized.endsWith("/api/chess")) {
            url = normalized + "/public/position";
        } else {
            url = normalized + "/api/chess/public/position";
        }
        String payload = boardStatePayload(t);
        try {
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                    .timeout(java.time.Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            this.apiClient().sendAsync(req, java.net.http.HttpResponse.BodyHandlers.ofString())
                    .thenAccept(res -> {
                        if (res.statusCode() >= 400) {
                            this.getLogger().warning("API push failed for " + t.id + ": HTTP " + res.statusCode() + " " + res.body());
                        }
                    })
                    .exceptionally(ex -> {
                        this.getLogger().warning("API push failed for " + t.id + ": " + ex.getMessage());
                        return null;
                    });
        } catch (Exception ex) {
            this.getLogger().warning("API push build failed for " + t.id + ": " + ex.getMessage());
        }
    }

    private String boardStatePayload(Table t) {
        StringBuilder sb = new StringBuilder();
        sb.append('{');
        sb.append("\"board_id\":\"").append(json(this.getConfig().getString("api-board-prefix", "") + t.id)).append('"');
        sb.append(",\"turn\":\"").append(t.game.turn == 1 ? "w" : "b").append('"');
        String status = statusText(t);
        sb.append(",\"status_text\":\"").append(json(status)).append('"');
        if (t.kind == Game.Kind.CHESS) {
            sb.append(",\"fen\":\"").append(json(toFen(t))).append('"');
        }
        if (t.lastFrom >= 0 && t.lastTo >= 0) {
            sb.append(",\"last_move\":{\"from\":\"").append(Game.name(t.lastFrom)).append("\",\"to\":\"").append(Game.name(t.lastTo)).append("\"}");
        }
        sb.append(",\"pieces\":{");
        boolean first = true;
        for (int i = 0; i < 64; i++) {
            int piece = t.game.board[i];
            if (piece == 0) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(Game.name(i)).append("\":{");
            sb.append("\"type\":\"").append(json(pieceType(t.kind, piece))).append('"');
            sb.append(",\"color\":\"").append(piece > 0 ? "w" : "b").append('"');
            sb.append(",\"name\":\"").append(json(pieceName(t.kind, piece))).append('"');
            sb.append('}');
        }
        sb.append('}');
        sb.append(",\"board\":[");
        for (int i = 0; i < 64; i++) {
            if (i > 0) sb.append(',');
            sb.append(t.game.board[i]);
        }
        sb.append(']');
        sb.append('}');
        return sb.toString();
    }

    private String statusText(Table t) {
        String result = t.game.result();
        if (result != null) return result;
        if (t.white == null || t.black == null) return "Ожидание игроков";
        String turn = t.game.turn == 1 ? "Ход белых" : "Ход чёрных";
        if (t.kind == Game.Kind.CHESS && t.game.check(t.game.turn)) turn += " (шах)";
        return turn;
    }

    private static String pieceType(Game.Kind kind, int piece) {
        if (kind == Game.Kind.CHECKERS) {
            return Math.abs(piece) == 2 ? "k" : "m";
        }
        return switch (Math.abs(piece)) {
            case 1 -> "p";
            case 2 -> "n";
            case 3 -> "b";
            case 4 -> "r";
            case 5 -> "q";
            default -> "k";
        };
    }

    private static String toFen(Table t) {
        StringBuilder sb = new StringBuilder();
        for (int rank = 7; rank >= 0; rank--) {
            int empty = 0;
            for (int file = 0; file < 8; file++) {
                int piece = t.game.board[file + rank * 8];
                if (piece == 0) {
                    empty++;
                    continue;
                }
                if (empty > 0) {
                    sb.append(empty);
                    empty = 0;
                }
                sb.append(fenPiece(piece));
            }
            if (empty > 0) sb.append(empty);
            if (rank > 0) sb.append('/');
        }
        sb.append(' ').append(t.game.turn == 1 ? 'w' : 'b').append(' ');
        String castling = castlingFen(t.game.rights);
        sb.append(castling.isEmpty() ? "-" : castling).append(' ');
        sb.append(t.game.ep >= 0 ? Game.name(t.game.ep) : "-").append(' ');
        sb.append(Math.max(0, t.game.halfmoves)).append(' ');
        sb.append(1);
        return sb.toString();
    }

    private static String castlingFen(int rights) {
        StringBuilder sb = new StringBuilder();
        if ((rights & 1) != 0) sb.append('K');
        if ((rights & 2) != 0) sb.append('Q');
        if ((rights & 4) != 0) sb.append('k');
        if ((rights & 8) != 0) sb.append('q');
        return sb.toString();
    }

    private static char fenPiece(int piece) {
        char c = switch (Math.abs(piece)) {
            case 1 -> 'p';
            case 2 -> 'n';
            case 3 -> 'b';
            case 4 -> 'r';
            case 5 -> 'q';
            default -> 'k';
        };
        return piece > 0 ? Character.toUpperCase(c) : c;
    }

    private static String pieceName(Game.Kind kind, int piece) {
        String color = piece > 0 ? "white" : "black";
        String type;
        if (kind == Game.Kind.CHECKERS) {
            type = Math.abs(piece) == 2 ? "king" : "man";
        } else {
            type = switch (Math.abs(piece)) {
                case 1 -> "pawn";
                case 2 -> "knight";
                case 3 -> "bishop";
                case 4 -> "rook";
                case 5 -> "queen";
                default -> "king";
            };
        }
        return color + "_" + type;
    }

    private static String json(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    public class Table {
        public final String id;
        public final Location base;
        public final Game.Kind kind;
        public Game game;
        public UUID white;
        public UUID black;
        public UUID drawOffer;
        public int selected = -1;
        public int lastFrom = -1;
        public int lastTo = -1;
        final List<Entity> entities = new ArrayList<Entity>();
        final BlockDisplay[] tiles = new BlockDisplay[64];
        final Interaction[] hits = new Interaction[64];
        final ItemDisplay[] pieces = new ItemDisplay[64];
        TextDisplay label;

        Table(String id, Location base, Game.Kind kind) {
            this.id = id;
            this.base = base;
            this.kind = kind;
            this.game = new Game(kind);
        }

        boolean has(UUID id) {
            return id.equals(this.white) || id.equals(this.black);
        }

        void say(String s) {
            UUID[] uuids = new UUID[]{this.white, this.black};
            for (UUID id : uuids) {
                if (id == null) continue;
                Player p = Bukkit.getPlayer((UUID) id);
                if (p != null) {
                    p.sendMessage("§6[" + this.id + "] §f" + s);
                }
            }
        }

        void clearEntities() {
            this.entities.forEach(Entity::remove);
            this.entities.clear();
            java.util.Arrays.fill(this.tiles, null);
            java.util.Arrays.fill(this.hits, null);
            java.util.Arrays.fill(this.pieces, null);
            this.label = null;
        }

        void reset() {
            this.white = null;
            this.black = null;
            this.drawOffer = null;
            this.selected = -1;
            this.lastFrom = -1;
            this.lastTo = -1;
            this.game = new Game(this.kind);
            Boardgames.this.refresh(this);
        }
    }
}