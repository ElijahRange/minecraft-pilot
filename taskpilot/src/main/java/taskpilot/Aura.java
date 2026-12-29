package taskpilot;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.RangedAttackMob;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ProjectileWeaponItem;
import net.minecraft.world.item.component.ItemAttributeModifiers;

/**
 * Hits monsters from further away than the crosshair reaches, and without turning to them. The server only asks how far
 * it is from the eyes to the body. Only ever hits monsters: for hitting an item, an orb or an arrow it throws the player out.
 */
final class Aura {
	/** The server lets 6 pass. The rest is for lag, in which they keep walking. */
	static final double REACH = 4.9;
	/** Every swing of the pickaxe empties the weapon's charge, so it has to stop digging a little before they are in reach. */
	private static final double READY = 6.5;
	/** A creeper takes four hits, and lights its fuse at 3 blocks. */
	private static final double CREEPER_READY = 8;
	/** Closer than this and it steps back. They reach a little more than 1. */
	private static final double CLOSE = 2.4;
	private static final int BACK = 4;
	/** Less than this isn't worth a hit: for half a second after it, a real one counts for less. */
	private static final double WORTH = 2;
	/** Too hurt to spend time on something that shoots from further away than this. */
	private static final double SHORT = 2.9;
	/** So close that it can bite. */
	private static final double BITE = 2.5;
	/** How long to wait for one that does not come closer or that cannot be hit. */
	private static final int PATIENCE = 60;
	private static final int FORGET = 400;
	/** That many hits without any effect, and it is left alone. */
	private static final int USELESS = 6;
	private static final int SAME_LEVEL = 4;
	/** Somebody walking about beside a monster would have it change weapons all the time, and each change empties the charge. */
	private static final int CAREFUL = 100;

	private final Minecraft mc;
	private final LocalPlayer player;
	private final Terrain terrain;
	private final Bag bag;
	private final boolean on;
	/** Since when the weapon in hand has been charging. The client doesn't know that digging empties it on the server. */
	private int emptied;
	private ItemStack held = ItemStack.EMPTY;
	private int waiting;
	private int hitId = -1;
	private float hitHealth;
	private int useless;
	private int carefulUntil;
	private final Map<Integer, Integer> ignored = new HashMap<>();

	Aura(Minecraft mc, Terrain terrain, Bag bag, Tricks tricks) {
		this.mc = mc;
		this.player = terrain.player;
		this.terrain = terrain;
		this.bag = bag;
		this.on = tricks.on(Tricks.Kind.AURA);
		this.emptied = player.tickCount;
	}

	/** After the keys for this tick are set. */
	void act(Controls controls) {
		ItemStack now = player.getMainHandItem();
		if (controls.attack || controls.use || !ItemStack.isSameItem(held, now)) {
			emptied = player.tickCount;
		}
		held = now;
	}

	/** Returns true while the hand is needed for fighting and the task should wait. hurt: leaves alone what shoots, unless it is close. */
	boolean tick(boolean hurt) {
		if (!on) {
			return false;
		}
		boolean near = strike(true, hurt);
		boolean coming = near || !hurt && !player.isUsingItem() && foes(CREEPER_READY).stream().anyMatch(e -> !shoots(e) && gap(e) <= (e instanceof Creeper ? CREEPER_READY : READY)
				&& Math.abs(e.getY() - player.getY()) < SAME_LEVEL);
		if (!coming) {
			waiting = 0;
			return false;
		}
		if (++waiting > PATIENCE) {
			return false;
		}
		if (!near) {
			arm(false);
		}
		return true;
	}

	/**
	 * Hits something within reach if the weapon is charged. arm: may take another weapon in hand for it. Returns whether
	 * there is anything to hit.
	 */
	boolean strike(boolean arm, boolean hurt) {
		return on && strike(foes(REACH).stream().filter(e -> !hurt || !shoots(e) || gap(e) <= SHORT).toList(), arm);
	}

	/** One particular animal, from as far away as monsters. Without a sword when others stand beside it. */
	boolean hunt(LivingEntity prey) {
		return gap(prey) <= REACH && player.hasLineOfSight(prey) && strike(List.of(prey), true);
	}

	private boolean strike(List<LivingEntity> foes, boolean arm) {
		LivingEntity foe = foes.stream().min(Comparator.comparingInt(this::urgency).thenComparingDouble(this::gap)).orElse(null);
		if (foe == null) {
			return false;
		}
		boolean careful = careful(foe);
		boolean ready = arm ? arm(careful) : (!careful || !sweeps(player.getMainHandItem())) && modified(player.getMainHandItem(), Attributes.ATTACK_DAMAGE, 1) >= WORTH;
		if (ready && charged() && !player.isUsingItem()) {
			hit(foe);
		}
		return true;
	}

	/**
	 * Under a closed lid. Hits what stands around up there: the server doesn't ask whether there is a block in between. The
	 * weakest goes first, because none of them can hit back, and otherwise all of them only get hurt a little.
	 */
	boolean throughLid() {
		LivingEntity foe = !on ? null : around(REACH, e -> true).stream().min(Comparator.comparingDouble(LivingEntity::getHealth)).orElse(null);
		return foe != null && strike(List.of(foe), true);
	}

	/** What bites and is too close. */
	boolean crowded() {
		return on && !biters().isEmpty() && biters().stream().anyMatch(e -> gap(e) < CLOSE);
	}

	/** Away from everything that bites. All of it is slower than the player. */
	PathSearch.Goal room() {
		List<BlockPos> from = biters().stream().map(LivingEntity::blockPosition).toList();
		return PathSearch.within(pos -> from.stream().allMatch(p -> p.distSqr(pos) >= BACK * BACK), player.blockPosition());
	}

	private List<LivingEntity> biters() {
		return foes(REACH).stream().filter(e -> !shoots(e)).toList();
	}

	/** What lights a fuse first, then what bites or shoots, and then what still has to walk. */
	private int urgency(LivingEntity e) {
		return e instanceof Creeper ? 0 : gap(e) <= BITE || shoots(e) ? 1 : 2;
	}

	/** For the game, a drowned without a trident and a skeleton with a sword are shooters as well. */
	static boolean shoots(LivingEntity e) {
		ItemStack item = e.getMainHandItem();
		return e instanceof Witch || e instanceof RangedAttackMob && (item.getItem() instanceof ProjectileWeaponItem || item.is(Items.TRIDENT));
	}

	/** One more hit, right now, and this one is no danger any more. */
	boolean finishes(LivingEntity foe) {
		return on && charged() && !player.isUsingItem() && gap(foe) <= REACH && foe.getHealth() <= modified(player.getMainHandItem(), Attributes.ATTACK_DAMAGE, 1)
				&& player.hasLineOfSight(foe) && !company(foe);
	}

	private void hit(LivingEntity foe) {
		if (foe.getId() == hitId && foe.getHealth() >= hitHealth) {
			if (++useless >= USELESS) {
				Pilot.debug("hitting " + foe.getType().toShortString() + " does nothing");
				ignored.put(foe.getId(), player.tickCount + FORGET);
				useless = 0;
			}
		} else {
			useless = 0;
		}
		hitId = foe.getId();
		hitHealth = foe.getHealth();
		// What a sword pushes away besides goes where the player looks.
		look((float) Math.toDegrees(Math.atan2(foe.getZ() - player.getZ(), foe.getX() - player.getX())) - 90f);
		mc.gameMode.attack(player, foe);
		look(player.getYRot());
		emptied = player.tickCount;
		waiting = 0;
		Pilot.debug("aura hits " + foe.getType().toShortString() + " with " + foe.getHealth() + " health at " + Math.round(gap(foe) * 10) / 10.0);
	}

	private void look(float yaw) {
		player.connection.send(new ServerboundMovePlayerPacket.Rot(yaw, player.getXRot(), player.onGround(), player.horizontalCollision));
	}

	private boolean charged() {
		ItemStack item = player.getMainHandItem();
		// One tick more, because the server only notices the new item in the tick after.
		return ItemStack.isSameItem(held, item) && player.tickCount - emptied >= 20 / modified(item, Attributes.ATTACK_SPEED, Attributes.DEFAULT_ATTACK_SPEED) + 0.5;
	}

	private static double modified(ItemStack stack, Holder<Attribute> attribute, double base) {
		return stack.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY).compute(attribute, base, EquipmentSlot.MAINHAND);
	}

	// ---- What with ----

	/** Whether to keep away from the sword, because it would hit somebody besides. Goes on for a while. Also asked for with the cheat off. */
	boolean careful(LivingEntity foe) {
		if (company(foe)) {
			carefulUntil = player.tickCount + CAREFUL;
		}
		return player.tickCount < carefulUntil;
	}

	/** Takes the sword in hand, which is quicker than an axe, or the pickaxe when there is neither. careful: nothing that also hits what stands beside the target. */
	boolean arm(boolean careful) {
		Predicate<ItemStack> blunt = s -> Bag.usablePickaxe(s) || Bag.weapon(s) && !sweeps(s);
		Predicate<ItemStack> wanted = careful || !bag.hasWeapon() ? blunt : bag.count(Aura::sweeps) > 0 ? Aura::sweeps : Bag::weapon;
		return bag.count(wanted) == 0 ? !careful || !sweeps(player.getMainHandItem()) : bag.equip(wanted);
	}

	private static boolean sweeps(ItemStack stack) {
		return stack.is(ItemTags.SWORDS);
	}

	/** A villager, a friend, somebody's dog, close enough for a sword to hit them as well. A bit further than the server looks, for lag. */
	private boolean company(LivingEntity target) {
		return !terrain.level.getEntitiesOfClass(LivingEntity.class, target.getBoundingBox().inflate(1.6, 0.6, 1.6),
				e -> e != player && e != target && e.isAlive() && !foe(e) && e.distanceToSqr(player) < 16).isEmpty();
	}

	// ---- Whom ----

	private List<LivingEntity> foes(double range) {
		return around(range, player::hasLineOfSight);
	}

	private List<LivingEntity> around(double range, Predicate<LivingEntity> which) {
		return terrain.level.getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(range),
				e -> foe(e) && gap(e) <= range && ignored.getOrDefault(e.getId(), 0) < player.tickCount && which.test(e));
	}

	/** One with a name belongs to somebody, until it attacks. A warden is better left asleep. */
	private boolean foe(LivingEntity e) {
		return Guard.hostile(e) && !(e instanceof Warden) && (!e.hasCustomName() || player.hurtTime > 0 && player.getLastDamageSource() != null && player.getLastDamageSource().getEntity() == e);
	}

	private double gap(LivingEntity e) {
		return Math.sqrt(e.getBoundingBox().distanceToSqr(player.getEyePosition()));
	}
}
