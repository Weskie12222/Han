package com.tractorsub.entity;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;

import com.tractorsub.ModItems;
import com.tractorsub.TractorSubMod;

/**
 * Drives like a tractor on land. In water the driver steers up and down by
 * looking up or down while holding W. The driver mines much faster, and holding
 * the sprint key with W runs a drill that digs a tunnel where the driver looks.
 */
public class SubmarineEntity extends VehicleMob {
	/** Top speed under water, in blocks per tick (0.4 = 8 blocks per second). */
	private static final double WATER_SPEED = 0.4;
	/** Looking within this many degrees of level keeps the current depth. */
	private static final float LEVEL_ZONE = 12.0F;
	private static final float MAX_DIVE_ANGLE = 60.0F;

	/**
	 * How many times faster the driver breaks blocks. The game makes mining 5 times
	 * slower while off the ground, so part of this only cancels that penalty.
	 */
	private static final double MINING_BOOST = 40.0;
	/** How far ahead the drill clears, in blocks. */
	private static final double DRILL_REACH = 2.25;
	/** Tunnel height, tall enough for the driver sitting on top. */
	private static final double DRILL_HEIGHT = 2.7;

	private static final Identifier MINING_ID = TractorSubMod.id("submarine_mining");
	private static final Identifier UNDERWATER_MINING_ID = TractorSubMod.id("submarine_underwater_mining");

	public SubmarineEntity(EntityType<? extends SubmarineEntity> type, Level level) {
		super(type, level);
	}

	public static AttributeSupplier.Builder createSubmarineAttributes() {
		return createVehicleAttributes(0.18); // slower than the tractor on land
	}

	@Override
	protected Item pickupItem() {
		return ModItems.SUBMARINE;
	}

	@Override
	public void travel(Vec3 input) {
		if (!this.isInWater()) {
			super.travel(input);
			return;
		}

		Vec3 target = Vec3.ZERO;

		if (this.getControllingPassenger() instanceof Player driver) {
			Vec3 heading = this.heading(driver);
			target = heading.scale(input.z * WATER_SPEED);

			// Climb over the edge when driving into a shore (not while diving).
			if (this.horizontalCollision && input.z > 0.0 && heading.y >= 0.0) {
				target = new Vec3(target.x, 0.3, target.z);
			}
		} else if (this.isUnderWater()) {
			target = new Vec3(0.0, 0.05, 0.0); // an empty submarine floats up
		}

		this.setDeltaMovement(this.getDeltaMovement().lerp(target, 0.2));
		this.move(MoverType.SELF, this.getDeltaMovement());
	}

	/** The direction the submarine is steering: its own turn plus the driver's up/down look. */
	private Vec3 heading(Player driver) {
		float look = driver.getXRot(); // positive = looking down

		if (Math.abs(look) < LEVEL_ZONE) {
			look = 0.0F;
		}

		float pitch = Mth.clamp(look, -MAX_DIVE_ANGLE, MAX_DIVE_ANGLE) * Mth.DEG_TO_RAD;
		float yaw = this.getYRot() * Mth.DEG_TO_RAD;

		return new Vec3(
				-Mth.sin(yaw) * Mth.cos(pitch),
				-Mth.sin(pitch),
				Mth.cos(yaw) * Mth.cos(pitch));
	}

	// ---- faster mining for the driver ----

	private static void addMiningBoost(Player driver) {
		addModifier(driver.getAttribute(Attributes.BLOCK_BREAK_SPEED), new AttributeModifier(
				MINING_ID, MINING_BOOST - 1.0, AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL));
		// 0.2 is the normal underwater mining speed; adding 0.8 makes it full speed.
		addModifier(driver.getAttribute(Attributes.SUBMERGED_MINING_SPEED), new AttributeModifier(
				UNDERWATER_MINING_ID, 0.8, AttributeModifier.Operation.ADD_VALUE));
	}

	private static void addModifier(AttributeInstance attribute, AttributeModifier modifier) {
		if (attribute != null && !attribute.hasModifier(modifier.id())) {
			attribute.addTransientModifier(modifier); // transient: never saved to the world
		}
	}

	private static void removeMiningBoost(Player driver) {
		AttributeInstance mining = driver.getAttribute(Attributes.BLOCK_BREAK_SPEED);
		AttributeInstance underwater = driver.getAttribute(Attributes.SUBMERGED_MINING_SPEED);

		if (mining != null) {
			mining.removeModifier(MINING_ID);
		}

		if (underwater != null) {
			underwater.removeModifier(UNDERWATER_MINING_ID);
		}
	}

	@Override
	protected void removePassenger(Entity passenger) {
		super.removePassenger(passenger);

		// Runs when the driver gets out, and when the submarine is destroyed.
		if (passenger instanceof Player player) {
			removeMiningBoost(player);
		}
	}

	// ---- the drill ----

	/** Breaks the blocks in front of the submarine, dropping them as items. */
	private void drill(ServerLevel level, ServerPlayer driver) {
		if (!driver.mayBuild()) {
			return; // adventure and spectator mode
		}

		Vec3 heading = this.heading(driver);

		for (double distance = 0.0; distance <= DRILL_REACH; distance += 0.75) {
			AABB box = this.getBoundingBox()
					.move(heading.x * distance, heading.y * distance, heading.z * distance)
					.inflate(0.2, 0.0, 0.2);
			// Start just above the bottom so level driving does not dig up the floor.
			BlockPos from = BlockPos.containing(box.minX, box.minY + 0.05, box.minZ);
			BlockPos to = BlockPos.containing(box.maxX, box.minY + DRILL_HEIGHT, box.maxZ);

			for (BlockPos pos : BlockPos.betweenClosed(from, to)) {
				this.drillBlock(level, driver, pos.immutable());
			}
		}
	}

	private void drillBlock(ServerLevel level, ServerPlayer driver, BlockPos pos) {
		BlockState state = level.getBlockState(pos);

		// Leave air and liquids, unbreakable blocks such as bedrock, and chests,
		// furnaces and other blocks that store things.
		if (state.isAir() || state.getBlock() instanceof LiquidBlock || state.hasBlockEntity()
				|| state.getDestroySpeed(level, pos) < 0.0F) {
			return;
		}

		// Respect spawn protection and land-claim mods.
		if (!level.mayInteract(driver, pos)
				|| !PlayerBlockBreakEvents.BEFORE.invoker().beforeBlockBreak(level, driver, pos, state, null)) {
			return;
		}

		level.destroyBlock(pos, !driver.isCreative(), driver);
	}

	@Override
	public boolean isPushedByFluid() {
		return false; // currents do not drag the submarine around
	}

	@Override
	public void tick() {
		super.tick();

		if (this.level() instanceof ServerLevel serverLevel
				&& this.getControllingPassenger() instanceof ServerPlayer driver) {
			addMiningBoost(driver);

			// Drill while the driver holds both W and sprint.
			if (driver.getLastClientInput().forward() && driver.getLastClientInput().sprint()) {
				this.drill(serverLevel, driver);
			}
		}

		// The cabin keeps everyone on board breathing and able to see.
		if (!this.level().isClientSide() && this.isInWater() && this.tickCount % 10 == 0) {
			for (Entity passenger : this.getPassengers()) {
				if (passenger instanceof LivingEntity living) {
					living.addEffect(new MobEffectInstance(MobEffects.WATER_BREATHING, 40, 0, false, false));
					living.addEffect(new MobEffectInstance(MobEffects.NIGHT_VISION, 260, 0, false, false));
				}
			}
		}
	}
}
