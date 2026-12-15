package com.example.companion;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.network.PlayerListEntry;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.slot.Slot;
import net.minecraft.text.Text;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Real 3D pet (client-side) that follows you, reads what YOUR client can see (inventory, surroundings, open GUI, chat),
 * and shows AI answers above its head.  Ask with:  pet <sawal>   (typed in chat, never sent to the server)
 *                                              or  /pet <sawal>
 */
public class CompanionClient implements ClientModInitializer {
	// ---------- config ("permissions" = share* flags) ----------
	static class Config {
		String apiKey = "";
		String model = "claude-haiku-5-5";
		List<String> auctionTitleWords = List.of("auction");
		List<String> ordersTitleWords = List.of("order");
		boolean shareStats = true;       // health, hunger, level, xyz, dimension, biome, time, weather
		boolean shareInventory = true;   // your inventory and armor
		boolean shareNearby = true;      // mobs/players around you + what your crosshair points at
		boolean shareScreen = true;      // items+lore of the GUI you have open (auction, orders, chests...)
		boolean shareChat = true;        // last chat/system lines (e.g. /bal replies)
		boolean sharePlayerList = true;  // names in the tab list
	}
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static Config cfg = new Config();

	// ---------- pet state ----------
	private static Entity pet;
	private static ClientWorld petWorld;
	private static int tickCount = 0;
	private static List<String> nameChunks = List.of();
	private static long chunkStart = 0;
	private static final long CHUNK_MS = 2300;
	private static final String IDLE_NAME = "§6Pet";

	// ---------- knowledge ----------
	private static final Map<String, double[]> AUC = new HashMap<>();
	private static final Map<String, double[]> ORD = new HashMap<>();
	private static String lastSignature = "";
	private static final Map<String, List<double[]>> HIST = new HashMap<>();   // item -> [{auction min, time}]
	private static final Map<String, Set<String>> PREV_KEYS = new HashMap<>(); // screen title -> listings seen last scan
	private static final List<String[]> GONE = new ArrayList<>();               // {listing, time}
	private static final Deque<String> CHAT_LOG = new ArrayDeque<>();
	private static final List<String[]> HISTORY = new ArrayList<>(); // {question, answer}
	private static final HttpClient HTTP = HttpClient.newHttpClient();
	private static final Pattern PRICE = Pattern.compile("\\$\\s*([\\d,]+(?:\\.\\d+)?)\\s*([kKmMbB])?");

	@Override
	public void onInitializeClient() {
		loadConfig();
		loadMemory();

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			tickCount++;
			if (client.player == null || client.world == null) { pet = null; petWorld = null; return; }
			ensurePet(client);
			movePet(client);
			updateName();
			if (tickCount % 20 == 0 && client.currentScreen instanceof HandledScreen<?> hs) scanMarket(client, hs);
		});

		ClientReceiveMessageEvents.GAME.register((msg, overlay) -> { if (!overlay) log(msg.getString()); });
		ClientReceiveMessageEvents.CHAT.register((msg, signed, sender, params, ts) -> log(msg.getString()));

		// typing  "pet kya haal hai"  in chat asks the pet instead of sending to the server
		ClientSendMessageEvents.ALLOW_CHAT.register(message -> {
			String m = message.trim();
			if (m.toLowerCase(Locale.ROOT).startsWith("pet ") && m.length() > 4) { ask(m.substring(4).trim()); return false; }
			return true;
		});

		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
			dispatcher.register(ClientCommandManager.literal("pet")
				.then(ClientCommandManager.literal("data").executes(c -> { chat(snapshot(MinecraftClient.getInstance())); return 1; }))
				.then(ClientCommandManager.literal("forget").executes(c -> {
					HISTORY.clear(); AUC.clear(); ORD.clear(); HIST.clear(); GONE.clear(); PREV_KEYS.clear(); lastSignature = ""; saveMemory(); say("Sab bhool gaya."); return 1; }))
				.then(ClientCommandManager.argument("q", StringArgumentType.greedyString())
					.executes(c -> { ask(StringArgumentType.getString(c, "q")); return 1; }))));
	}

	// ---------- the 3D pet ----------
	private static void ensurePet(MinecraftClient mc) {
		if (pet != null && !pet.isRemoved() && petWorld == mc.world) return;
		petWorld = mc.world;
		Entity e = EntityType.ALLAY.create(mc.world, SpawnReason.COMMAND);
		if (e == null) return;
		e.setId(-0x5E7);                       // negative id: never clashes with real server entities
		e.setNoGravity(true);
		e.setSilent(true);
		e.setCustomName(Text.literal(IDLE_NAME));
		e.setCustomNameVisible(true);
		e.setPosition(mc.player.getX(), mc.player.getY() + 1.9, mc.player.getZ());
		mc.world.addEntity(e);
		pet = e;
	}

	private static void movePet(MinecraftClient mc) {
		if (pet == null) return;
		PlayerEntity p = mc.player;
		double yaw = Math.toRadians(p.getYaw());
		double bob = Math.sin(tickCount * 0.12) * 0.12;
		Vec3d target = new Vec3d(
			p.getX() + Math.sin(yaw) * 1.3 - Math.cos(yaw) * 0.9,   // behind + right
			p.getY() + 1.9 + bob,
			p.getZ() - Math.cos(yaw) * 1.3 - Math.sin(yaw) * 0.9);
		Vec3d cur = new Vec3d(pet.getX(), pet.getY(), pet.getZ());
		Vec3d next = cur.distanceTo(target) > 12 ? target : cur.lerp(target, 0.2);
		pet.setPosition(next.x, next.y, next.z);
		pet.setVelocity(Vec3d.ZERO);
		float yawDeg = p.getYaw();
		pet.setYaw(yawDeg);
		pet.setHeadYaw(yawDeg);
		pet.setBodyYaw(yawDeg);
	}

	private static void updateName() {
		if (pet == null) return;
		String name = IDLE_NAME;
		if (!nameChunks.isEmpty()) {
			int idx = (int) ((System.currentTimeMillis() - chunkStart) / CHUNK_MS);
			if (idx < nameChunks.size()) name = "§f" + nameChunks.get(idx);
			else nameChunks = List.of();
		}
		pet.setCustomName(Text.literal(name));
	}

	/** Nametags don't wrap, so long answers are cut into short pieces shown one after another above the head. */
	private static void showAboveHead(String text) {
		List<String> out = new ArrayList<>();
		StringBuilder line = new StringBuilder();
		for (String w : text.replace("\n", " ").split("\\s+")) {
			if (line.length() + w.length() + 1 > 34 && line.length() > 0) { out.add(line.toString()); line.setLength(0); }
			if (line.length() > 0) line.append(' ');
			line.append(w);
		}
		if (line.length() > 0) out.add(line.toString());
		nameChunks = out;
		chunkStart = System.currentTimeMillis();
	}

	// ---------- market (auction/orders) ----------
	private record Listing(String name, int count, double unit) {}

	private static void scanMarket(MinecraftClient client, HandledScreen<?> hs) {
		String title = hs.getTitle().getString().toLowerCase(Locale.ROOT);
		boolean orders = matches(title, cfg.ordersTitleWords), auction = !orders && matches(title, cfg.auctionTitleWords);
		if (!orders && !auction) return;
		Map<String, List<Listing>> by = new TreeMap<>();
		for (Slot slot : hs.getScreenHandler().slots) {
			if (slot.inventory == client.player.getInventory()) continue;
			ItemStack st = slot.getStack();
			if (st.isEmpty()) continue;
			Listing l = parsePrice(st);
			if (l != null) by.computeIfAbsent(l.name(), k -> new ArrayList<>()).add(l);
		}
		if (by.isEmpty()) return;
		long now = System.currentTimeMillis();
		for (var e : by.entrySet()) {
			DoubleSummaryStatistics s = e.getValue().stream().mapToDouble(Listing::unit).summaryStatistics();
			if (auction) AUC.put(e.getKey(), new double[]{s.getMin(), now});
			else ORD.put(e.getKey(), new double[]{s.getMax(), now});
		}
		if (auction) {
			Set<String> keys = new HashSet<>();
			for (var e : by.entrySet()) {
				for (Listing l : e.getValue()) keys.add(l.name() + " x" + l.count() + " @" + fmt(l.unit()));
				double mn = e.getValue().stream().mapToDouble(Listing::unit).min().orElse(0);
				List<double[]> h = HIST.computeIfAbsent(e.getKey(), k -> new ArrayList<>());
				if (h.isEmpty() || (h.get(h.size() - 1)[0] != mn && now - h.get(h.size() - 1)[1] > 60_000L)) {
					h.add(new double[]{mn, now});
					while (h.size() > 40) h.remove(0);
				}
			}
			Set<String> prev = PREV_KEYS.get(title);
			if (prev != null && !prev.isEmpty()) {
				Set<String> still = new HashSet<>(prev);
				still.retainAll(keys);
				if (still.size() * 2 >= prev.size()) { // same page/filter as last scan, so missing = gone
					List<String> gone = new ArrayList<>();
					for (String k : prev) if (!keys.contains(k)) gone.add(k);
					for (String k : gone) GONE.add(new String[]{k, String.valueOf(now)});
					while (GONE.size() > 40) GONE.remove(0);
					if (!gone.isEmpty()) say("Shayad bik gaya: " + gone.get(0) + (gone.size() > 1 ? " (+" + (gone.size() - 1) + " aur)" : ""));
				}
			}
			PREV_KEYS.put(title, keys);
		}
		String sig = buildMarket();
		if (!sig.equals(lastSignature)) { lastSignature = sig; saveMemory(); say((auction ? "Auction" : "Orders") + " scan ho gaya (" + by.size() + " items). /pet <sawal> poocho!"); }
	}

	private static String buildMarket() {
		long cutoff = System.currentTimeMillis() - 24L * 60 * 60_000L;
		AUC.values().removeIf(v -> v[1] < cutoff);
		ORD.values().removeIf(v -> v[1] < cutoff);
		StringBuilder sb = new StringBuilder("AUCTION (sabse sasta per item):\n");
		AUC.forEach((k, v) -> sb.append("- ").append(k).append(": ").append(fmt(v[0])).append(age(v[1])).append("\n"));
		sb.append("ORDERS (sabse zyada dene wala per item):\n");
		ORD.forEach((k, v) -> sb.append("- ").append(k).append(": ").append(fmt(v[0])).append(age(v[1])).append("\n"));
		sb.append("FLIP candidates (AH se kharido, order fill karo):\n");
		boolean any = false;
		for (var e : AUC.entrySet()) {
			double[] o = ORD.get(e.getKey());
			if (o != null && o[0] > e.getValue()[0]) {
				any = true;
				sb.append(String.format("- %s: AH %s -> order %s (profit/item %s)\n", e.getKey(), fmt(e.getValue()[0]), fmt(o[0]), fmt(o[0] - e.getValue()[0])));
			}
		}
		if (!any) sb.append("- koi nahi (dono screens ke kai pages scan karo)\n");
		GONE.removeIf(g -> Long.parseLong(g[1]) < cutoff);
		sb.append("PRICE TREND (auction min, purana -> naya):\n");
		HIST.forEach((k, h) -> { if (h.size() >= 2) sb.append("- ").append(k).append(": ").append(fmt(h.get(0)[0]))
			.append(" -> ").append(fmt(h.get(h.size() - 1)[0])).append(" (").append(h.size()).append(" scans)\n"); });
		sb.append("SHAYAD BIK GAYI (listing gayab hui; pakka nahi, expire/cancel bhi ho sakti hai):\n");
		for (String[] g : GONE) sb.append("- ").append(g[0]).append(age(Double.parseDouble(g[1]))).append("\n");
		return sb.toString();
	}

	private static String age(double t) {
		long m = (System.currentTimeMillis() - (long) t) / 60_000L;
		return m < 1 ? " (abhi)" : m < 120 ? " (" + m + " min pehle)" : " (" + (m / 60) + " ghante pehle)";
	}

	private static boolean matches(String title, List<String> words) {
		for (String w : words) if (title.contains(w.toLowerCase(Locale.ROOT))) return true;
		return false;
	}

	private static Listing parsePrice(ItemStack st) {
		LoreComponent lore = st.get(DataComponentTypes.LORE);
		if (lore == null) return null;
		for (Text line : lore.lines()) {
			String s = line.getString();
			Matcher m = PRICE.matcher(s);
			if (!m.find()) continue;
			double v = Double.parseDouble(m.group(1).replace(",", ""));
			if (m.group(2) != null) switch (Character.toLowerCase(m.group(2).charAt(0))) {
				case 'k' -> v *= 1_000; case 'm' -> v *= 1_000_000; case 'b' -> v *= 1_000_000_000; }
			String low = s.toLowerCase(Locale.ROOT);
			double unit = (low.contains("each") || low.contains("per")) ? v : v / Math.max(1, st.getCount());
			return new Listing(st.getName().getString(), st.getCount(), unit);
		}
		return null;
	}

	private static String fmt(double v) {
		if (v >= 1e9) return String.format("$%.2fB", v / 1e9);
		if (v >= 1e6) return String.format("$%.2fM", v / 1e6);
		if (v >= 1e3) return String.format("$%.2fK", v / 1e3);
		return String.format("$%.2f", v);
	}

	// ---------- what the pet can "see" (only what your own client already knows) ----------
	private static void log(String s) {
		if (s == null || s.isBlank()) return;
		CHAT_LOG.addLast(s.length() > 200 ? s.substring(0, 200) : s);
		while (CHAT_LOG.size() > 15) CHAT_LOG.removeFirst();
	}

	private static String snapshot(MinecraftClient mc) {
		StringBuilder sb = new StringBuilder();
		PlayerEntity p = mc.player;
		ClientWorld w = mc.world;
		if (p == null || w == null) return "(game me nahi ho)";
		if (cfg.shareStats) {
			sb.append("PLAYER: ").append(p.getName().getString())
				.append(" | HP ").append(Math.round(p.getHealth())).append(" | hunger ").append(p.getHungerManager().getFoodLevel())
				.append(" | level ").append(p.experienceLevel)
				.append(String.format(" | xyz %.0f %.0f %.0f", p.getX(), p.getY(), p.getZ()))
				.append(" | dim ").append(w.getRegistryKey().getValue())
				.append(" | biome ").append(w.getBiome(p.getBlockPos()).getKey().map(k -> k.getValue().toString()).orElse("?"))
				.append(" | daytime ").append(w.getTimeOfDay() % 24000).append(w.isRaining() ? " | baarish" : "").append("\n");
		}
		if (cfg.shareInventory) {
			Map<String, Integer> inv = new TreeMap<>();
			for (int i = 0; i < p.getInventory().size(); i++) {
				ItemStack s = p.getInventory().getStack(i);
				if (!s.isEmpty()) inv.merge(s.getName().getString(), s.getCount(), Integer::sum);
			}
			sb.append("INVENTORY: ");
			inv.forEach((k, v) -> sb.append(k).append(" x").append(v).append(", "));
			sb.append("\n");
		}
		if (cfg.shareNearby) {
			sb.append("NEARBY (16 blocks): ");
			int n = 0;
			for (LivingEntity e : w.getEntitiesByClass(LivingEntity.class, p.getBoundingBox().expand(16), x -> x != p && x != pet)) {
				if (n++ >= 15) break;
				sb.append(e.getName().getString()).append(String.format(" (%.0fm), ", e.distanceTo(p)));
			}
			HitResult hit = mc.crosshairTarget;
			if (hit instanceof BlockHitResult bh && hit.getType() == HitResult.Type.BLOCK)
				sb.append("\nCROSSHAIR: block ").append(w.getBlockState(bh.getBlockPos()).getBlock().getName().getString());
			else if (hit instanceof EntityHitResult eh)
				sb.append("\nCROSSHAIR: ").append(eh.getEntity().getName().getString());
			sb.append("\n");
		}
		if (cfg.shareScreen && mc.currentScreen instanceof HandledScreen<?> hs) {
			sb.append("OPEN SCREEN '").append(hs.getTitle().getString()).append("':\n");
			int n = 0;
			for (Slot slot : hs.getScreenHandler().slots) {
				if (slot.inventory == p.getInventory() || slot.getStack().isEmpty()) continue;
				if (n++ >= 45) break;
				ItemStack st = slot.getStack();
				sb.append("- ").append(st.getName().getString()).append(" x").append(st.getCount());
				LoreComponent lore = st.get(DataComponentTypes.LORE);
				if (lore != null) {
					int k = 0;
					for (Text t : lore.lines()) { String s = t.getString().trim(); if (!s.isEmpty() && k++ < 4) sb.append(" | ").append(s); }
				}
				sb.append("\n");
			}
		}
		if (cfg.shareChat && !CHAT_LOG.isEmpty()) sb.append("RECENT CHAT/SYSTEM:\n").append(String.join("\n", CHAT_LOG)).append("\n");
		if (cfg.sharePlayerList && mc.getNetworkHandler() != null) {
			sb.append("TAB LIST: ");
			int n = 0;
			for (PlayerListEntry e : mc.getNetworkHandler().getPlayerList()) { if (n++ >= 30) break; sb.append(e.getProfile().name()).append(", "); }
			sb.append("(").append(mc.getNetworkHandler().getPlayerList().size()).append(" total)\n");
		}
		sb.append("MARKET MEMORY:\n").append(buildMarket());
		return sb.toString();
	}

	// ---------- talking ----------
	private static void chat(String msg) {
		MinecraftClient mc = MinecraftClient.getInstance();
		mc.execute(() -> { if (mc.player != null) mc.player.sendMessage(Text.literal(msg), false); });
	}

	private static void say(String msg) {
		showAboveHead(msg);
		chat("§6[Pet] §f" + msg);
	}

	private static void ask(String q) {
		if (cfg.apiKey == null || cfg.apiKey.isBlank()) { say("AI ke liye config/companion.json mein apiKey daalo."); return; }
		MinecraftClient mc = MinecraftClient.getInstance();
		showAboveHead("Soch raha hoon...");
		String data = snapshot(mc); // read on the client thread (we are called from it)
		JsonObject body = new JsonObject();
		body.addProperty("model", cfg.model);
		body.addProperty("max_tokens", 400);
		body.addProperty("system", "Tum ek chhota orange Minecraft pet ho jo player ke saath udta hai (Donut SMP). Hinglish mein, bahut chhota jawab do "
			+ "(max 2-3 chhote vaakya, sir ke upar dikhega). Neeche diya game-data player ke client se aaya hai: use karo. "
			+ "Market data ke saath uski umar (kitne min/ghante pehle scan hua) bhi hai: purana data ho to bolo. Paisa kamane ke liye flip/farm/mining suggest karo aur farm sirf data mein high-daam wale farmable items ke liye. "
			+ "Jo tumhe pakka nahi pata wo mat banao; andaza ho to bolo 'andaza hai'. Data kam ho to bolo aur pages scan karo.");
		JsonArray msgs = new JsonArray();
		for (String[] h : HISTORY.subList(Math.max(0, HISTORY.size() - 10), HISTORY.size())) { msgs.add(msg("user", h[0])); msgs.add(msg("assistant", h[1])); }
		msgs.add(msg("user", "GAME DATA:\n" + data + "\nSAWAL: " + q));
		body.add("messages", msgs);
		HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.anthropic.com/v1/messages"))
			.header("x-api-key", cfg.apiKey).header("anthropic-version", "2023-06-01")
			.header("content-type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
		HTTP.sendAsync(req, HttpResponse.BodyHandlers.ofString()).thenAccept(r -> {
			try {
				JsonObject o = GSON.fromJson(r.body(), JsonObject.class);
				String ans = o.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
				HISTORY.add(new String[]{q, ans});
				while (HISTORY.size() > 30) HISTORY.remove(0);
				saveMemory();
				mc.execute(() -> say(ans));
			} catch (Exception ex) { mc.execute(() -> say("AI error (HTTP " + r.statusCode() + ")")); }
		}).exceptionally(ex -> { mc.execute(() -> say("Network error: " + ex.getMessage())); return null; });
	}

	private static JsonObject msg(String role, String content) {
		JsonObject m = new JsonObject();
		m.addProperty("role", role);
		m.addProperty("content", content);
		return m;
	}

	// ---------- persistent memory (config/companion_memory.json) ----------
	private static Path memPath() { return FabricLoader.getInstance().getConfigDir().resolve("companion_memory.json"); }

	private static void saveMemory() {
		try {
			JsonObject o = new JsonObject();
			JsonArray h = new JsonArray();
			for (String[] x : HISTORY) { JsonArray a = new JsonArray(); a.add(x[0]); a.add(x[1]); h.add(a); }
			o.add("history", h);
			o.add("auction", mapToJson(AUC));
			o.add("orders", mapToJson(ORD));
			JsonObject ph = new JsonObject();
			HIST.forEach((k, hv) -> { JsonArray a = new JsonArray(); for (double[] d : hv) { a.add(d[0]); a.add(d[1]); } ph.add(k, a); });
			o.add("priceHistory", ph);
			JsonArray gj = new JsonArray();
			for (String[] g : GONE) { JsonArray a = new JsonArray(); a.add(g[0]); a.add(g[1]); gj.add(a); }
			o.add("gone", gj);
			Files.writeString(memPath(), GSON.toJson(o));
		} catch (Exception ignored) {}
	}

	private static void loadMemory() {
		try {
			if (!Files.exists(memPath())) return;
			JsonObject o = GSON.fromJson(Files.readString(memPath()), JsonObject.class);
			if (o == null) return;
			for (var e : o.getAsJsonArray("history")) {
				JsonArray a = e.getAsJsonArray();
				HISTORY.add(new String[]{a.get(0).getAsString(), a.get(1).getAsString()});
			}
			jsonToMap(o.getAsJsonObject("auction"), AUC);
			jsonToMap(o.getAsJsonObject("orders"), ORD);
			if (o.has("priceHistory")) for (var e : o.getAsJsonObject("priceHistory").entrySet()) {
				JsonArray a = e.getValue().getAsJsonArray();
				List<double[]> h = new ArrayList<>();
				for (int i = 0; i + 1 < a.size(); i += 2) h.add(new double[]{a.get(i).getAsDouble(), a.get(i + 1).getAsDouble()});
				HIST.put(e.getKey(), h);
			}
			if (o.has("gone")) for (var e : o.getAsJsonArray("gone")) {
				JsonArray a = e.getAsJsonArray();
				GONE.add(new String[]{a.get(0).getAsString(), a.get(1).getAsString()});
			}
		} catch (Exception ignored) {}
	}

	private static JsonObject mapToJson(Map<String, double[]> m) {
		JsonObject j = new JsonObject();
		m.forEach((k, v) -> { JsonArray a = new JsonArray(); a.add(v[0]); a.add(v[1]); j.add(k, a); });
		return j;
	}

	private static void jsonToMap(JsonObject j, Map<String, double[]> m) {
		if (j == null) return;
		for (var e : j.entrySet()) {
			JsonArray a = e.getValue().getAsJsonArray();
			m.put(e.getKey(), new double[]{a.get(0).getAsDouble(), a.get(1).getAsDouble()});
		}
	}

	// ---------- config io ----------
	private static Path cfgPath() { return FabricLoader.getInstance().getConfigDir().resolve("companion.json"); }
	private static void loadConfig() {
		try {
			if (Files.exists(cfgPath())) { Config c = GSON.fromJson(Files.readString(cfgPath()), Config.class); if (c != null) cfg = c; }
			Files.writeString(cfgPath(), GSON.toJson(cfg));
		} catch (Exception ignored) {}
	}
}
