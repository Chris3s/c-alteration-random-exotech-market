package assortment_of_things.exotech.submarkets

import assortment_of_things.exotech.ExoUtils
import assortment_of_things.exotech.intel.event.ExotechEventIntel
import assortment_of_things.strings.RATItems
import com.fs.starfarer.api.EveryFrameScript
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.*
import com.fs.starfarer.api.campaign.SubmarketPlugin.OnClickAction
import com.fs.starfarer.api.campaign.SubmarketPlugin.PlayerEconomyImpactMode
import com.fs.starfarer.api.campaign.econ.CommodityOnMarketAPI
import com.fs.starfarer.api.campaign.econ.SubmarketAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.impl.campaign.fleets.FleetFactoryV3
import com.fs.starfarer.api.impl.campaign.fleets.FleetParamsV3
import com.fs.starfarer.api.impl.campaign.ids.Commodities
import com.fs.starfarer.api.impl.campaign.ids.FleetTypes
import com.fs.starfarer.api.impl.campaign.submarkets.BaseSubmarketPlugin
import com.fs.starfarer.api.loading.FighterWingSpecAPI
import com.fs.starfarer.api.loading.WeaponSpecAPI
import com.fs.starfarer.api.util.WeightedRandomPicker
import org.lazywizard.lazylib.MathUtils
import java.util.*


/**
 * Drop-in replacement for RAT's ExotechSubmarketPlugin (Amelie's Supply / rat_exoship_market).
 * Same package and class name as the original - this class is loaded from a separate mod
 * whose jar loads after RAT's, so it shadows/replaces RAT's original class at runtime.
 * RAT's own submarkets.csv is untouched; its "script" column already points at this
 * exact fully-qualified class name.
 *
 * The only behavioral changes from the original are in addLimitedCargo() (randomized alteration
 * pool instead of 3 hardcoded ones, max 2 copies of any single alteration) and the addition of
 * a 30-day refresh timer inside updateCargoPrePlayerInteraction().
 */
class ExotechSubmarketPlugin : BaseSubmarketPlugin(), EveryFrameScript {

    companion object {
        private const val ALTERATION_ITEM_ID = "rat_alteration_install"
        private const val MAX_COPIES_PER_ALTERATION = 2
        private const val REFRESH_INTERVAL_DAYS = 30f
    }

    override fun init(submarket: SubmarketAPI?) {
        super.init(submarket)
        Global.getLogger(ExotechSubmarketPlugin::class.java).info("CExotech: override CExotechSubmarketPlugin.init() called - this is the custom class")
        market.primaryEntity.addScript(this)
    }

    var first = false
    private var daysSinceLastAlterationRefresh = 0f

    override fun updateCargoPrePlayerInteraction() {
        val seconds = Global.getSector().clock.convertToSeconds(sinceLastCargoUpdate)
        sinceLastCargoUpdate = 0f

        if (okToUpdateShipsAndWeapons()) {

            if (cargo == null) {
                cargo = Global.getFactory().createCargo(true)
            }

            if (!first) {
                first = true
                addLimitedCargo()
            } else {
                // Track days passed and re-roll the alteration pool periodically.
                daysSinceLastAlterationRefresh += Global.getSector().clock.convertToDays(seconds)
                if (daysSinceLastAlterationRefresh >= REFRESH_INTERVAL_DAYS) {
                    daysSinceLastAlterationRefresh = 0f
                    val oldAlts = cargo.stacksCopy.filter { it.specialDataIfSpecial?.id == ALTERATION_ITEM_ID }
                    for (stack in oldAlts) {
                        cargo.removeStack(stack)
                    }
                    addRandomAlterations()
                }
            }

            sinceSWUpdate = 0f

            var altStacks = cargo.stacksCopy.filter { it.specialItemSpecIfSpecial?.id == ALTERATION_ITEM_ID || it.specialItemSpecIfSpecial?.id == RATItems.CONSUMEABLE_INDUSTRY_BP }

            cargo.clear()
            cargo.initMothballedShips("rat_exotech")
            cargo.mothballedShips.clear()

            market.getCommodityData(Commodities.SUPPLIES).playerDemandPriceMod.modifyFlat("rat_exo_commodities", 100f)
            market.getCommodityData(Commodities.SUPPLIES).playerSupplyPriceMod.modifyFlat("rat_exo_commodities", 100f)

            market.getCommodityData(Commodities.FUEL).playerDemandPriceMod.modifyFlat("rat_exo_commodities", 20f)
            market.getCommodityData(Commodities.FUEL).playerSupplyPriceMod.modifyFlat("rat_exo_commodities", 20f)

            // rat_alteration_install isn't a registered commodity (it's a special-item id),
            // so we can't use market.getCommodityData() for it like fuel/supplies above.
            // ExoData.alterationPriceMod is the actual price lever RAT uses for these items.
            ExoUtils.getExoData().alterationPriceMod = 2.5f // 10x the original default of 0.25f

            cargo.addSupplies(MathUtils.getRandomNumberInRange(300f, 500f))
            cargo.addFuel(MathUtils.getRandomNumberInRange(800f, 1500f))

            addEquipment()
            addExoShips()

            for (stack in altStacks) {
                cargo.addFromStack(stack)
            }
        }
        getCargo().sort()
    }

    override fun isDone(): Boolean {
        return false
    }

    override fun runWhilePaused(): Boolean {
        return true
    }

    override fun advance(amount: Float) {
        super.advance(amount)
    }

    fun addLimitedCargo() {
        Global.getLogger(ExotechSubmarketPlugin::class.java).info("CExotech: addLimitedCargo() called")
        addRandomAlterations()
        cargo.addSpecial(SpecialItemData(RATItems.CONSUMEABLE_INDUSTRY_BP, "rat_asteroid_mining"), 1f)
    }

    /**
     * Adds 3-6 randomized rat_alteration-tagged hull mods, weighted by rarity,
     * capped at MAX_COPIES_PER_ALTERATION copies of any single one.
     */
    fun addRandomAlterations() {
        val allAlterations = Global.getSettings().allHullModSpecs.filter {
            it.hasTag("rat_alteration")
        }
        Global.getLogger(ExotechSubmarketPlugin::class.java).info("CExotech: addRandomAlterations() found ${allAlterations.size} candidates tagged rat_alteration")
        if (allAlterations.isEmpty()) {
            Global.getLogger(ExotechSubmarketPlugin::class.java).warn("CExotech: no hull mods with tag 'rat_alteration' found - nothing added")
            return
        }

        val weights = WeightedRandomPicker<String>()
        for (hmod in allAlterations) {
            weights.add(hmod.id, hmod.rarity)
        }

        val targetCount = MathUtils.getRandomNumberInRange(3, 6)
        val copiesPicked = HashMap<String, Int>()
        var rollsAttempted = 0
        val maxRolls = targetCount * 10

        var picksAdded = 0
        while (picksAdded < targetCount && rollsAttempted < maxRolls) {
            rollsAttempted++
            val pickedModId = weights.pick() ?: continue

            val currentCopies = copiesPicked.getOrDefault(pickedModId, 0)
            if (currentCopies >= MAX_COPIES_PER_ALTERATION) continue

            copiesPicked[pickedModId] = currentCopies + 1
            cargo.addSpecial(SpecialItemData(ALTERATION_ITEM_ID, pickedModId), 1f)
            picksAdded++
        }
        Global.getLogger(ExotechSubmarketPlugin::class.java).info("CExotech: added $picksAdded alteration stack(s) after $rollsAttempted roll(s)")
    }

    override fun getTariff(): Float {
        if (ExotechEventIntel.get() != null) {
            if (ExotechEventIntel.get()!!.isStageActive(ExotechEventIntel.Stage.INDEBTED)) {
                return 0.1f
            }
        }
        return 0.3f
    }

    fun addEquipment() {

        var count = MathUtils.getRandomNumberInRange(30, 50)

        var weights = WeightedRandomPicker<Any>()

        weights.add(Global.getSettings().getFighterWingSpec("rat_protostar_wing"), 0.5f)
        weights.add(Global.getSettings().getFighterWingSpec("rat_nightblade_wing"), 0.5f)
        weights.add(Global.getSettings().getFighterWingSpec("rat_dawnblade_wing"), 0.25f)

        weights.add(Global.getSettings().getWeaponSpec("rat_hyper_dart"), 1f)
        weights.add(Global.getSettings().getWeaponSpec("rat_hyper_javelin"), 0.5f)

        weights.add(Global.getSettings().getWeaponSpec("rat_moonlight_lance"), 0.7f)
        weights.add(Global.getSettings().getWeaponSpec("rat_stardust_lance"), 0.75f)

        weights.add(Global.getSettings().getWeaponSpec("rat_p_wave_launcher"), 1f)
        weights.add(Global.getSettings().getWeaponSpec("rat_starburst"), 1f)

        for (i in 0 until count) {
            var pick = weights.pick()
            if (pick is FighterWingSpecAPI) {
                cargo.addFighters(pick.id, 1)
            }
            if (pick is WeaponSpecAPI) {
                cargo.addWeapons(pick.weaponId, 1)
            }
        }
    }

    fun addExoShips() {
        val params = FleetParamsV3(null,
            submarket.market.locationInHyperspace,
            "rat_exotech",
            5f,
            FleetTypes.PATROL_MEDIUM,
            200f,  // combatPts
            0f,  // freighterPts
            0f,  // tankerPts
            0f,  // transportPts
            0f,  // linerPts
            5f,  // utilityPts
            5f // qualityMod
        )
        params.random = Random()
        params.withOfficers = false
        params.forceAllowPhaseShipsEtc = true

        val fleet = FleetFactoryV3.createFleet(params)
        fleet.cargo.addCrew(1000)
        for (member in fleet.fleetData.membersListCopy) {
            cargo.mothballedShips.addFleetMember(member)
            member.repairTracker.isMothballed = true
            member.repairTracker.cr = 0.7f
        }
    }

    override fun getName(): String? {
        return submarket.spec.name
    }

    override fun getStockpileLimit(com: CommodityOnMarketAPI?): Int {
        return 9999
    }

    //Lock Items
    override fun isIllegalOnSubmarket(commodityId: String, action: SubmarketPlugin.TransferAction): Boolean {
        if (action == SubmarketPlugin.TransferAction.PLAYER_SELL) return true
        if (commodityId == Commodities.SUPPLIES) return false
        if (commodityId == Commodities.FUEL) return false
        return !ExoUtils.getExoData().canBuyItems
    }

    override fun isIllegalOnSubmarket(stack: CargoStackAPI, action: SubmarketPlugin.TransferAction): Boolean {
        if (action == SubmarketPlugin.TransferAction.PLAYER_SELL) return true
        if (stack.commodityId == Commodities.SUPPLIES) return false
        if (stack.commodityId == Commodities.FUEL) return false
        return !ExoUtils.getExoData().canBuyItems
    }

    override fun getIllegalTransferText(stack: CargoStackAPI, action: SubmarketPlugin.TransferAction): String? {
        if (action == SubmarketPlugin.TransferAction.PLAYER_SELL) {
            return "You can not sell commodities to Amelie"
        }
        else if (!ExoUtils.getExoData().canBuyItems) {
            return "Amelie needs more influence to be able to transfer items to you."
        }
        return ""
    }

    private fun getRequiredLevelAssumingLegal(stack: CargoStackAPI, action: SubmarketPlugin.TransferAction): RepLevel? {
        return RepLevel.VENGEFUL
    }

    private fun getRequiredLevelAssumingLegal(commodityId: String, action: SubmarketPlugin.TransferAction): RepLevel? {
        return RepLevel.VENGEFUL
    }

    //Lock Ships
    override fun isIllegalOnSubmarket(member: FleetMemberAPI, action: SubmarketPlugin.TransferAction): Boolean {
        if (action == SubmarketPlugin.TransferAction.PLAYER_SELL) return true
        return !ExoUtils.getExoData().canBuyShips
    }

    override fun getIllegalTransferText(member: FleetMemberAPI, action: SubmarketPlugin.TransferAction): String? {
        if (action == SubmarketPlugin.TransferAction.PLAYER_SELL) {
            return "You can not sell ships to Amelie"
        }
        else if (!ExoUtils.getExoData().canBuyShips) {
            return "Amelie needs more influence to be able to transfer ships to you."
        }
        return ""
    }

    private fun getRequiredLevelAssumingLegal(member: FleetMemberAPI, action: SubmarketPlugin.TransferAction): RepLevel? {
        return RepLevel.VENGEFUL
    }

    override fun isEnabled(ui: CoreUIAPI): Boolean {
        return true
    }

    override fun getOnClickAction(ui: CoreUIAPI?): OnClickAction? {
        return OnClickAction.OPEN_SUBMARKET
    }

    override fun getPlayerEconomyImpactMode(): PlayerEconomyImpactMode? {
        return PlayerEconomyImpactMode.NONE
    }

    override fun isMilitaryMarket(): Boolean {
        return true
    }
}