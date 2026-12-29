package de.funsmp.funauction;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.command.*;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.ChatColor;
import org.bukkit.inventory.ItemStack;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.Component;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class FunAuction extends JavaPlugin implements Listener, CommandExecutor {
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private final Set<UUID> busy = ConcurrentHashMap.newKeySet();
    private final Map<UUID, View> views = new HashMap<>();
    private final Map<UUID, Inventory> openedInventories = new HashMap<>();
    private Economy economy;
    private Connection db;
    private NamespacedKey listingKey;
    private FileConfiguration messages;

    private record Listing(long id, UUID seller, String sellerName, double price, long expires, ItemStack item) {}
    private record View(String type, int page, String query) {}

    @Override public void onEnable() {
        saveDefaultConfig();
        saveResource("messages.yml", false);
        messages = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(new File(getDataFolder(), "messages.yml"));
        listingKey = new NamespacedKey(this, "listing");
        if (!openDatabase()) { getLogger().severe("Could not initialize SQLite; disabling plugin."); Bukkit.getPluginManager().disablePlugin(this); return; }
        RegisteredServiceProvider<Economy> rsp = Bukkit.getServicesManager().getRegistration(Economy.class);
        if (rsp != null) economy = rsp.getProvider();
        if (economy == null) getLogger().warning("Vault economy provider not found. Buying is disabled until one is available.");
        Objects.requireNonNull(getCommand("ah")).setExecutor(this);
        Bukkit.getPluginManager().registerEvents(this, this);
        expireListings();
        Bukkit.getScheduler().runTaskTimer(this, this::expireListings, 20L * 60, 20L * 60);
        Bukkit.getScheduler().runTaskTimer(this, this::deliverPending, 20L * 5, 20L * 60);
        getLogger().info("FunAuction enabled.");
    }

    @Override public void onDisable() {
        views.clear(); openedInventories.clear();
        if (db != null) try { db.close(); } catch (SQLException e) { getLogger().warning(e.getMessage()); }
    }

    private boolean openDatabase() {
        try {
            Files.createDirectories(getDataFolder().toPath());
            Path path = getDataFolder().toPath().resolve(getConfig().getString("database.file", "auctions.db"));
            db = DriverManager.getConnection("jdbc:sqlite:" + path);
            try (Statement s = db.createStatement()) {
                s.execute("PRAGMA journal_mode=WAL"); s.execute("PRAGMA foreign_keys=ON");
                s.executeUpdate("CREATE TABLE IF NOT EXISTS listings(id INTEGER PRIMARY KEY AUTOINCREMENT,seller TEXT NOT NULL,seller_name TEXT NOT NULL,price REAL NOT NULL,item TEXT NOT NULL,material TEXT NOT NULL DEFAULT 'STONE',created INTEGER NOT NULL,expires INTEGER NOT NULL,status TEXT NOT NULL DEFAULT 'ACTIVE')");
                try { s.executeUpdate("ALTER TABLE listings ADD COLUMN material TEXT NOT NULL DEFAULT 'STONE'"); } catch (SQLException ignored) { }
                s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_listings_status_expiry ON listings(status,expires)");
                s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_listings_seller ON listings(seller,status)");
                s.executeUpdate("CREATE TABLE IF NOT EXISTS transactions(id INTEGER PRIMARY KEY AUTOINCREMENT,listing_id INTEGER NOT NULL,buyer TEXT NOT NULL,seller TEXT NOT NULL,price REAL NOT NULL,item TEXT NOT NULL,created INTEGER NOT NULL)");
                s.executeUpdate("CREATE TABLE IF NOT EXISTS deliveries(id INTEGER PRIMARY KEY AUTOINCREMENT,player TEXT NOT NULL,item TEXT NOT NULL,reason TEXT NOT NULL,created INTEGER NOT NULL)");
            }
            return true;
        } catch (Exception e) { getLogger().severe("SQLite initialization failed: " + e.getMessage()); return false; }
    }

    private String serialize(ItemStack item) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (BukkitObjectOutputStream out = new BukkitObjectOutputStream(bytes)) { out.writeObject(item.clone()); }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }
    private ItemStack deserialize(String encoded) throws IOException, ClassNotFoundException {
        byte[] bytes = Base64.getDecoder().decode(encoded);
        try (BukkitObjectInputStream in = new BukkitObjectInputStream(new ByteArrayInputStream(bytes))) {
            Object value = in.readObject();
            if (!(value instanceof ItemStack item) || item.getType().isAir()) throw new IOException("Invalid stored item");
            return item;
        }
    }

    private String msg(String key) {
        String prefix = messages.getString("prefix", "<white>Fun</white><aqua>Auction</aqua> <dark_gray>»</dark_gray> <white>");
        return prefix + messages.getString("messages." + key, "<red>Missing message: " + key);
    }
    private void send(CommandSender sender, String key) { sender.sendMessage(MM.deserialize(msg(key))); }
    private void send(CommandSender sender, String key, Map<String,String> values) {
        String value = msg(key); for (var entry : values.entrySet()) value = value.replace("<" + entry.getKey() + ">", entry.getValue());
        sender.sendMessage(MM.deserialize(value));
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            if (!(sender instanceof Player p)) { send(sender, "player-only"); return true; }
            if (!p.hasPermission("funauction.use")) { send(p, "no-permission"); return true; }
            openMain(p, 0, "");
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "sell" -> {
                if (!(sender instanceof Player p)) { send(sender, "player-only"); return true; }
                if (!p.hasPermission("funauction.sell")) { send(p, "no-permission"); return true; }
                if (args.length != 2) { send(p, "usage"); return true; }
                double price;
                try { price = Double.parseDouble(args[1]); } catch (NumberFormatException ex) { send(p, "invalid-price"); return true; }
                createListing(p, price);
            }
            case "search" -> {
                if (!(sender instanceof Player p)) { send(sender, "player-only"); return true; }
                if (!p.hasPermission("funauction.use")) { send(p, "no-permission"); return true; }
                if (args.length < 2) { send(p, "usage"); return true; }
                openMain(p,0,"all::"+String.join(" ",Arrays.copyOfRange(args,1,args.length)));
            }
            case "category" -> {
                if (!(sender instanceof Player p)) { send(sender, "player-only"); return true; }
                if (!p.hasPermission("funauction.use")) { send(p,"no-permission"); return true; }
                if (args.length != 2 || getConfig().getStringList("categories."+args[1].toLowerCase(Locale.ROOT)).isEmpty()) { send(p,"usage"); return true; }
                openMain(p,0,args[1].toLowerCase(Locale.ROOT)+"::");
            }
            case "listings" -> {
                if (!(sender instanceof Player p)) { send(sender, "player-only"); return true; }
                if (!p.hasPermission("funauction.use")) { send(p,"no-permission"); return true; }
                openOwn(p, 0);
            }
            case "history" -> {
                if (!(sender instanceof Player p)) { send(sender, "player-only"); return true; }
                if (!p.hasPermission("funauction.use")) { send(p,"no-permission"); return true; }
                openHistory(p, 0);
            }
            case "reload" -> {
                if (!sender.hasPermission("funauction.admin.reload")) { send(sender, "no-permission"); return true; }
                reloadConfig(); messages = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(new File(getDataFolder(), "messages.yml"));
                send(sender, "reload");
            }
            default -> send(sender, "usage");
        }
        return true;
    }

    private void createListing(Player p, double price) {
        if (!Double.isFinite(price) || price < getConfig().getDouble("auction.minimum-price", .01)) { send(p, "invalid-price"); return; }
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand.getType().isAir()) { send(p, "hand-empty"); return; }
        if (!getConfig().getBoolean("auction.allow-shulker-boxes", false) && hand.getType().name().endsWith("SHULKER_BOX")) { p.sendMessage(MM.deserialize(msg("unavailable"))); return; }
        try {
            if (countActive(p.getUniqueId()) >= getConfig().getInt("auction.max-listings-per-player", 10)) { send(p, "limit"); return; }
            String stored = serialize(hand);
            long now = System.currentTimeMillis(), expiry = now + getConfig().getLong("auction.duration-hours", 168) * 3_600_000L;
            try (PreparedStatement ps = db.prepareStatement("INSERT INTO listings(seller,seller_name,price,item,material,created,expires,status) VALUES(?,?,?,?,?,?,?,'ACTIVE')")) {
                ps.setString(1,p.getUniqueId().toString()); ps.setString(2,p.getName()); ps.setDouble(3,price); ps.setString(4,stored); ps.setString(5,hand.getType().name()); ps.setLong(6,now); ps.setLong(7,expiry); ps.executeUpdate();
            }
            p.getInventory().setItemInMainHand(null);
            send(p, "listed", Map.of("price", String.format(Locale.US, "%.2f", price)));
        } catch (Exception e) { getLogger().severe("Could not list item: " + e.getMessage()); p.sendMessage(MM.deserialize(msg("unavailable"))); }
    }

    private int countActive(UUID uuid) throws SQLException {
        try (PreparedStatement ps=db.prepareStatement("SELECT COUNT(*) FROM listings WHERE seller=? AND status='ACTIVE'")) {
            ps.setString(1,uuid.toString()); try(ResultSet rs=ps.executeQuery()){return rs.next()?rs.getInt(1):0;}
        }
    }
    private List<Listing> loadListings(String where, String order, int limit, int offset, Object... params) throws SQLException, IOException, ClassNotFoundException {
        List<Listing> result=new ArrayList<>();
        String sql="SELECT id,seller,seller_name,price,expires,item FROM listings WHERE "+where+" ORDER BY "+order+" LIMIT ? OFFSET ?";
        try(PreparedStatement ps=db.prepareStatement(sql)){
            int i=1; for(Object param:params) ps.setObject(i++,param); ps.setInt(i++,limit); ps.setInt(i,offset);
            try(ResultSet rs=ps.executeQuery()){while(rs.next()) result.add(new Listing(rs.getLong(1),UUID.fromString(rs.getString(2)),rs.getString(3),rs.getDouble(4),rs.getLong(5),deserialize(rs.getString(6))));}
        } return result;
    }

    private void openMain(Player p,int page,String query) {
        int rows=Math.max(3,Math.min(6,getConfig().getInt("gui.rows",6))), size=rows*9;
        Inventory inv=Bukkit.createInventory(null,size,MM.deserialize(getConfig().getString("gui.title","<white>Fun</white><aqua>Auction</aqua>")));
        fill(inv);
        String[] parts=query.split("::",2);
        String category=parts.length>0?parts[0]:"all";
        String search=parts.length>1?parts[1]:"";
        int pageSize=size-9;
        String categorySql="";
        if(!category.equalsIgnoreCase("all")) {
            List<String> configured=getConfig().getStringList("categories."+category);
            List<String> valid=new ArrayList<>();
            for(String raw:configured) { Material m=Material.matchMaterial(raw); if(m!=null && !m.isAir()) valid.add("'"+m.name()+"'"); }
            categorySql=valid.isEmpty()?" AND 1=0":" AND material IN ("+String.join(",",valid)+")";
        }
        try {
            String where="status='ACTIVE' AND expires>?"+categorySql+(search.isBlank()?"":" AND lower(seller_name || ' ' || id || ' ' || material) LIKE ?");
            List<Listing> list=loadListings(where,"created DESC",pageSize,page*pageSize,search.isBlank()?new Object[]{System.currentTimeMillis()}:new Object[]{System.currentTimeMillis(),"%"+search.toLowerCase(Locale.ROOT)+"%"});
            for(int i=0;i<list.size() && i<pageSize;i++) inv.setItem(i,listingIcon(list.get(i)));
        } catch(Exception e){getLogger().warning("Listing query failed: "+e.getMessage());}
        nav(inv,size,page,"main",query);
        inv.setItem(size-7,button(Material.COMPASS,"<aqua>Categories","categories"));
        views.put(p.getUniqueId(),new View("main",page,query)); openedInventories.put(p.getUniqueId(),inv); p.openInventory(inv);
    }

    private void openCategories(Player p,int page,String query) {
        Inventory inv=Bukkit.createInventory(null,27,MM.deserialize("<white>Fun</white><aqua>Auction</aqua> <dark_gray>|</dark_gray> <white>Categories"));
        String[] categories={"blocks","ores","equipment","farming"};
        Material[] icons={Material.BRICKS,Material.DIAMOND,Material.DIAMOND_SWORD,Material.WHEAT};
        for(int i=0;i<categories.length;i++) {
            String category=categories[i];
            inv.setItem(10+i*2,button(icons[i],"<aqua>"+capitalize(category)+" <gray>("+getConfig().getStringList("categories."+category).size()+")","category:"+category));
        }
        inv.setItem(22,button(Material.ARROW,"<yellow>Back","back"));
        views.put(p.getUniqueId(),new View("categories",page,query)); openedInventories.put(p.getUniqueId(),inv); p.openInventory(inv);
    }

    private void openConfirmation(Player p,long id) {
        try {
            List<Listing> found=loadListings("id=? AND status='ACTIVE' AND expires>?","created DESC",1,0,id,System.currentTimeMillis());
            if(found.isEmpty()){send(p,"unavailable");openMain(p,0,"");return;}
            Listing listing=found.get(0);
            Inventory inv=Bukkit.createInventory(null,27,MM.deserialize("<white>Fun</white><aqua>Auction</aqua> <dark_gray>|</dark_gray> <yellow>Confirm purchase"));
            ItemStack preview=listing.item().clone(); ItemMeta pm=preview.getItemMeta();
            pm.lore(List.of(MM.deserialize("<gray>Seller: <white>"+listing.sellerName()),MM.deserialize("<gray>Price: <gold>"+String.format(Locale.US,"%.2f",listing.price()))));
            preview.setItemMeta(pm); inv.setItem(13,preview);
            inv.setItem(11,button(Material.LIME_CONCRETE,"<green>Confirm purchase","confirm-buy"));
            inv.setItem(15,button(Material.RED_CONCRETE,"<red>Cancel","cancel-buy"));
            views.put(p.getUniqueId(),new View("confirm",0,Long.toString(id))); openedInventories.put(p.getUniqueId(),inv); p.openInventory(inv);
        } catch(Exception e){getLogger().warning("Could not open purchase confirmation: "+e.getMessage());send(p,"unavailable");}
    }

    private String capitalize(String value){return value.substring(0,1).toUpperCase(Locale.ROOT)+value.substring(1);}
    private void openOwn(Player p,int page) {
        int size=54; Inventory inv=Bukkit.createInventory(null,size,MM.deserialize("<white>Fun</white><aqua>Auction</aqua> <dark_gray>|</dark_gray> <white>My listings"));
        fill(inv);
        try { List<Listing> list=loadListings("seller=? AND status='ACTIVE'","created DESC",45,page*45,p.getUniqueId().toString()); for(int i=0;i<list.size()&&i<45;i++) inv.setItem(i,listingIcon(list.get(i))); } catch(Exception e){getLogger().warning(e.getMessage());}
        nav(inv,size,page,"own",""); views.put(p.getUniqueId(),new View("own",page,"")); openedInventories.put(p.getUniqueId(),inv); p.openInventory(inv);
    }
    private void openHistory(Player p,int page) {
        Inventory inv=Bukkit.createInventory(null,54,MM.deserialize("<white>Fun</white><aqua>Auction</aqua> <dark_gray>|</dark_gray> <white>History"));
        fill(inv);
        try(PreparedStatement ps=db.prepareStatement("SELECT item,price,created FROM transactions WHERE buyer=? ORDER BY created DESC LIMIT 45 OFFSET ?")){
            ps.setString(1,p.getUniqueId().toString());ps.setInt(2,page*45);
            try(ResultSet rs=ps.executeQuery()){int i=0;while(rs.next()&&i<45){ItemStack item=deserialize(rs.getString(1));ItemMeta meta=item.getItemMeta();List<Component> lore=new ArrayList<>();lore.add(MM.deserialize("<gray>Paid: <gold>"+String.format(Locale.US,"%.2f",rs.getDouble(2))));lore.add(MM.deserialize("<gray>Purchased: <white>"+new java.util.Date(rs.getLong(3))));meta.lore(lore);item.setItemMeta(meta);inv.setItem(i++,item);}}
        }catch(Exception e){getLogger().warning(e.getMessage());}
        nav(inv,54,page,"history","");views.put(p.getUniqueId(),new View("history",page,""));openedInventories.put(p.getUniqueId(),inv);p.openInventory(inv);
    }
    private void fill(Inventory inv) {
        Material material; try{material=Material.valueOf(getConfig().getString("gui.filler","BLACK_STAINED_GLASS_PANE"));}catch(Exception e){material=Material.BLACK_STAINED_GLASS_PANE;}
        ItemStack filler=new ItemStack(material); ItemMeta m=filler.getItemMeta();m.displayName(MM.deserialize(" "));filler.setItemMeta(m);
        for(int i=45;i<inv.getSize();i++)inv.setItem(i,filler);
    }
    private void nav(Inventory inv,int size,int page,String type,String query) {
        inv.setItem(size-9,button(Material.ARROW,"<yellow>Previous page", "prev"));
        inv.setItem(size-5,button(Material.BARRIER,"<red>Close","close"));
        inv.setItem(size-1,button(Material.ARROW,"<yellow>Next page","next"));
    }
    private ItemStack button(Material mat,String name,String action){ItemStack it=new ItemStack(mat);ItemMeta m=it.getItemMeta();m.displayName(MM.deserialize(name));m.getPersistentDataContainer().set(new NamespacedKey(this,"action"),PersistentDataType.STRING,action);it.setItemMeta(m);return it;}
    private ItemStack listingIcon(Listing listing) {
        ItemStack item=listing.item().clone(); ItemMeta meta=item.getItemMeta();
        List<Component> lore=meta.lore()==null?new ArrayList<>():new ArrayList<>(meta.lore());
        lore.add(MM.deserialize("<gray>Seller: <white>"+listing.sellerName()));
        lore.add(MM.deserialize("<gray>Price: <gold>"+String.format(Locale.US,"%.2f",listing.price())));
        lore.add(MM.deserialize("<gray>Expires: <white>"+new java.util.Date(listing.expires())));
        lore.add(MM.deserialize("<yellow>Click to purchase"));
        meta.lore(lore);meta.getPersistentDataContainer().set(listingKey,PersistentDataType.LONG,listing.id());item.setItemMeta(meta);return item;
    }

    @EventHandler public void onClick(InventoryClickEvent event) {
        if(!(event.getWhoClicked() instanceof Player p))return;
        View view=views.get(p.getUniqueId()); if(view==null)return;
        event.setCancelled(true);
        if(event.getClickedInventory()==null || event.getClickedInventory()!=event.getView().getTopInventory())return;
        int slot=event.getRawSlot(); if(slot<0||slot>=event.getView().getTopInventory().getSize())return;
        ItemStack clicked=event.getCurrentItem(); if(clicked==null||clicked.getType().isAir())return;
        ItemMeta meta=clicked.getItemMeta();
        String action=meta.getPersistentDataContainer().get(new NamespacedKey(this,"action"),PersistentDataType.STRING);
        if(action!=null){
            if(action.equals("close")){p.closeInventory();return;}
            if(action.equals("next")){render(p,view,view.page()+1);return;}
            if(action.equals("prev")){render(p,view,Math.max(0,view.page()-1));return;}
            if(action.equals("categories")){openCategories(p,view.page(),view.query());return;}
            if(action.equals("back")){openMain(p,view.page(),view.query());return;}
            if(action.startsWith("category:")){openMain(p,0,action.substring("category:".length())+"::");return;}
            if(action.equals("confirm-buy") && view.type().equals("confirm")){try{purchase(p,Long.parseLong(view.query()));}catch(NumberFormatException ignored){}return;}
            if(action.equals("cancel-buy") && view.type().equals("confirm")){openMain(p,0,"");return;}
        }
        Long id=meta.getPersistentDataContainer().get(listingKey,PersistentDataType.LONG);
        if(id!=null && view.type().equals("main")) openConfirmation(p,id);
        else if(id!=null && view.type().equals("own")) cancelListing(p,id);
    }
    private void render(Player p,View v,int page){switch(v.type()){case "main"->openMain(p,page,v.query());case "own"->openOwn(p,page);case "history"->openHistory(p,page);case "categories"->openCategories(p,page,v.query());}}
    @EventHandler public void onDrag(InventoryDragEvent e){if(e.getWhoClicked() instanceof Player p && views.containsKey(p.getUniqueId())) e.setCancelled(true);}
    @EventHandler public void onClose(InventoryCloseEvent e){if(e.getPlayer() instanceof Player p && openedInventories.get(p.getUniqueId())==e.getInventory()){openedInventories.remove(p.getUniqueId());views.remove(p.getUniqueId());}}

    private void purchase(Player buyer,long id) {
        if(economy==null){send(buyer,"economy");return;} if(!busy.add(buyer.getUniqueId()))return;
        boolean withdrawn=false, committed=false;
        double chargedAmount=0.0;
        try {
            db.setAutoCommit(false);
            Listing listing;
            try(PreparedStatement ps=db.prepareStatement("SELECT id,seller,seller_name,price,expires,item FROM listings WHERE id=? AND status='ACTIVE' AND expires>?")) {
                ps.setLong(1,id);ps.setLong(2,System.currentTimeMillis());try(ResultSet rs=ps.executeQuery()){if(!rs.next()){db.rollback();send(buyer,"unavailable");return;}listing=new Listing(rs.getLong(1),UUID.fromString(rs.getString(2)),rs.getString(3),rs.getDouble(4),rs.getLong(5),deserialize(rs.getString(6)));}
            }
            if(listing.seller().equals(buyer.getUniqueId())){db.rollback();send(buyer,"own-item");return;}
            try(PreparedStatement ps=db.prepareStatement("UPDATE listings SET status='SOLD' WHERE id=? AND status='ACTIVE'")){ps.setLong(1,id);if(ps.executeUpdate()!=1){db.rollback();send(buyer,"unavailable");return;}}
            double fee=Math.max(0,Math.min(100,getConfig().getDouble("auction.fee-percent",0)));
            double payout=listing.price()*(1.0-fee/100.0);
            var withdrawal=economy.withdrawPlayer(buyer,listing.price());
            if(!withdrawal.transactionSuccess()){db.rollback();buyer.sendMessage(MM.deserialize(msg("unavailable")));return;}
            withdrawn=true; chargedAmount=listing.price();
            String encoded=serialize(listing.item());
            try(PreparedStatement ps=db.prepareStatement("INSERT INTO transactions(listing_id,buyer,seller,price,item,created) VALUES(?,?,?,?,?,?)")){ps.setLong(1,id);ps.setString(2,buyer.getUniqueId().toString());ps.setString(3,listing.seller().toString());ps.setDouble(4,listing.price());ps.setString(5,encoded);ps.setLong(6,System.currentTimeMillis());ps.executeUpdate();}
            try(PreparedStatement ps=db.prepareStatement("INSERT INTO deliveries(player,item,reason,created) VALUES(?,?,?,?)")){ps.setString(1,buyer.getUniqueId().toString());ps.setString(2,encoded);ps.setString(3,"purchase");ps.setLong(4,System.currentTimeMillis());ps.executeUpdate();}
            db.commit();
            committed=true;
            depositSeller(listing.seller(),payout);
            deliverPendingFor(buyer);
            send(buyer,"sold");
            openMain(buyer,0,"");
        } catch(Exception e){
            try{db.rollback();}catch(SQLException ignored){}
            if(withdrawn && !committed) {
                try {
                    var refund=economy.depositPlayer(buyer,chargedAmount);
                    if(!refund.transactionSuccess())getLogger().severe("CRITICAL: refund failed for "+buyer.getUniqueId()+" after purchase error; amount="+chargedAmount);
                } catch(Exception refundError){getLogger().severe("CRITICAL: refund exception for "+buyer.getUniqueId()+": "+refundError.getMessage());}
            }
            getLogger().severe("Purchase failed: "+e.getMessage());send(buyer,"unavailable");
        }
        finally{try{db.setAutoCommit(true);}catch(SQLException ignored){}busy.remove(buyer.getUniqueId());}
    }
    private void depositSeller(UUID seller,double amount) {
        if(economy==null)return;
        Player online=Bukkit.getPlayer(seller);
        try {
            var response=online!=null?economy.depositPlayer(online,amount):economy.depositPlayer(Bukkit.getOfflinePlayer(seller),amount);
            if(!response.transactionSuccess()) {
                getLogger().severe("Seller payout failed for "+seller+"; amount="+amount+"; reason="+response.errorMessage);
                if(online!=null)online.sendMessage(MM.deserialize("<red>Your FunAuction sale payout failed. Please contact an administrator."));
            }
        } catch(Exception e) {
            getLogger().severe("Seller payout exception for "+seller+"; amount="+amount+": "+e.getMessage());
            if(online!=null)online.sendMessage(MM.deserialize("<red>Your FunAuction sale payout failed. Please contact an administrator."));
        }
    }
    private void cancelListing(Player p,long id) {
        try(PreparedStatement ps=db.prepareStatement("SELECT item FROM listings WHERE id=? AND seller=? AND status='ACTIVE'")){
            ps.setLong(1,id);ps.setString(2,p.getUniqueId().toString());try(ResultSet rs=ps.executeQuery()){if(!rs.next())return;String item=rs.getString(1);db.setAutoCommit(false);try(PreparedStatement up=db.prepareStatement("UPDATE listings SET status='CANCELLED' WHERE id=? AND seller=? AND status='ACTIVE'")){up.setLong(1,id);up.setString(2,p.getUniqueId().toString());if(up.executeUpdate()==1)queueDelivery(p.getUniqueId(),item,"cancelled");db.commit();}finally{db.setAutoCommit(true);}}
            deliverPendingFor(p);openOwn(p,0);
        }catch(Exception e){try{db.setAutoCommit(true);}catch(Exception ignored){}getLogger().warning("Cancel listing failed: "+e.getMessage());}
    }
    private void queueDelivery(UUID player,String item,String reason)throws SQLException{try(PreparedStatement ps=db.prepareStatement("INSERT INTO deliveries(player,item,reason,created) VALUES(?,?,?,?)")){ps.setString(1,player.toString());ps.setString(2,item);ps.setString(3,reason);ps.setLong(4,System.currentTimeMillis());ps.executeUpdate();}}
    private void expireListings() {
        if(db==null)return;
        try {
            db.setAutoCommit(false);
            try(PreparedStatement select=db.prepareStatement("SELECT id,seller,item FROM listings WHERE status='ACTIVE' AND expires<=?")) {
                select.setLong(1,System.currentTimeMillis());try(ResultSet rs=select.executeQuery()){while(rs.next())queueDelivery(UUID.fromString(rs.getString(2)),rs.getString(3),"expired");}
            }
            try(PreparedStatement update=db.prepareStatement("UPDATE listings SET status='EXPIRED' WHERE status='ACTIVE' AND expires<=?")){update.setLong(1,System.currentTimeMillis());update.executeUpdate();}
            db.commit();
        }catch(Exception e){try{db.rollback();}catch(Exception ignored){}getLogger().warning("Expiry processing failed: "+e.getMessage());}
        finally{try{db.setAutoCommit(true);}catch(Exception ignored){}}
        for(Player p:Bukkit.getOnlinePlayers())deliverPendingFor(p);
    }
    private void deliverPending(){for(Player p:Bukkit.getOnlinePlayers())deliverPendingFor(p);}
    private void deliverPendingFor(Player p){deliverPendingFor(p.getUniqueId(),p);}
    private void deliverPendingFor(UUID uuid){Player p=Bukkit.getPlayer(uuid);if(p!=null)deliverPendingFor(uuid,p);}
    private void deliverPendingFor(UUID uuid,Player p) {
        try(PreparedStatement ps=db.prepareStatement("SELECT id,item FROM deliveries WHERE player=? ORDER BY id LIMIT 100")){
            ps.setString(1,uuid.toString());try(ResultSet rs=ps.executeQuery()){while(rs.next()){long id=rs.getLong(1);ItemStack item=deserialize(rs.getString(2));Map<Integer,ItemStack> overflow=p.getInventory().addItem(item);for(ItemStack rest:overflow.values())p.getWorld().dropItemNaturally(p.getLocation(),rest);try(PreparedStatement del=db.prepareStatement("DELETE FROM deliveries WHERE id=?")){del.setLong(1,id);del.executeUpdate();}}}
        }catch(Exception e){getLogger().warning("Delivery failed for "+uuid+": "+e.getMessage());}
    }
}
