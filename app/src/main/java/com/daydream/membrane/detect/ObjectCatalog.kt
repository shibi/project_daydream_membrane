package com.daydream.membrane.detect

import kotlin.math.max
import kotlin.math.tan

/**
 * Offline facts for each COCO class the detector knows: a HUD category and a typical
 * longest dimension in meters, which lets us estimate distance from the box size.
 */
object ObjectCatalog {
    class Info(val category: String, val typicalSizeM: Float)

    private val table: Map<String, Info> = buildMap {
        fun put(category: String, size: Float, vararg labels: String) =
            labels.forEach { put(it, Info(category, size)) }

        put("HUMAN / PERSON", 1.70f, "person")
        put("VEHICLE / CYCLE", 1.70f, "bicycle")
        put("VEHICLE / ROAD", 4.50f, "car")
        put("VEHICLE / ROAD", 2.10f, "motorcycle")
        put("VEHICLE / AIR", 40f, "airplane")
        put("VEHICLE / ROAD", 12f, "bus")
        put("VEHICLE / RAIL", 25f, "train")
        put("VEHICLE / ROAD", 8f, "truck")
        put("VEHICLE / WATER", 6f, "boat")
        put("STREET / SIGNAL", 0.90f, "traffic light")
        put("STREET / UTILITY", 0.75f, "fire hydrant")
        put("STREET / SIGN", 0.75f, "stop sign")
        put("STREET / UTILITY", 1.50f, "parking meter")
        put("OUTDOOR / FURNITURE", 1.50f, "bench")
        put("ANIMAL / BIRD", 0.25f, "bird")
        put("ANIMAL / PET", 0.45f, "cat")
        put("ANIMAL / PET", 0.70f, "dog")
        put("ANIMAL / LIVESTOCK", 2.40f, "horse", "cow")
        put("ANIMAL / LIVESTOCK", 1.20f, "sheep")
        put("ANIMAL / WILD", 6f, "elephant")
        put("ANIMAL / WILD", 2f, "bear")
        put("ANIMAL / WILD", 2.40f, "zebra")
        put("ANIMAL / WILD", 5f, "giraffe")
        put("ACCESSORY / BAG", 0.50f, "backpack")
        put("ACCESSORY / RAIN", 1f, "umbrella")
        put("ACCESSORY / BAG", 0.35f, "handbag")
        put("APPAREL / NECKWEAR", 0.50f, "tie")
        put("ACCESSORY / LUGGAGE", 0.70f, "suitcase")
        put("SPORT / DISC", 0.27f, "frisbee")
        put("SPORT / WINTER", 1.70f, "skis")
        put("SPORT / WINTER", 1.50f, "snowboard")
        put("SPORT / BALL", 0.22f, "sports ball")
        put("SPORT / AIR", 1f, "kite")
        put("SPORT / BAT", 0.85f, "baseball bat")
        put("SPORT / GLOVE", 0.30f, "baseball glove")
        put("SPORT / BOARD", 0.80f, "skateboard")
        put("SPORT / BOARD", 2f, "surfboard")
        put("SPORT / RACKET", 0.68f, "tennis racket")
        put("KITCHEN / CONTAINER", 0.25f, "bottle")
        put("KITCHEN / GLASSWARE", 0.20f, "wine glass")
        put("KITCHEN / DRINKWARE", 0.10f, "cup")
        put("KITCHEN / UTENSIL", 0.19f, "fork")
        put("KITCHEN / UTENSIL", 0.22f, "knife")
        put("KITCHEN / UTENSIL", 0.17f, "spoon")
        put("KITCHEN / DISHWARE", 0.16f, "bowl")
        put("FOOD / FRUIT", 0.19f, "banana")
        put("FOOD / FRUIT", 0.08f, "apple", "orange")
        put("FOOD / MEAL", 0.12f, "sandwich")
        put("FOOD / VEGETABLE", 0.15f, "broccoli")
        put("FOOD / VEGETABLE", 0.18f, "carrot")
        put("FOOD / MEAL", 0.18f, "hot dog")
        put("FOOD / MEAL", 0.30f, "pizza")
        put("FOOD / DESSERT", 0.09f, "donut")
        put("FOOD / DESSERT", 0.22f, "cake")
        put("FURNITURE / SEATING", 0.90f, "chair")
        put("FURNITURE / SEATING", 2f, "couch")
        put("DECOR / PLANT", 0.50f, "potted plant")
        put("FURNITURE / BEDROOM", 2f, "bed")
        put("FURNITURE / TABLE", 1.60f, "dining table")
        put("FIXTURE / BATHROOM", 0.70f, "toilet")
        put("ELECTRONICS / DISPLAY", 1.20f, "tv")
        put("ELECTRONICS / COMPUTER", 0.33f, "laptop")
        put("ELECTRONICS / INPUT", 0.11f, "mouse")
        put("ELECTRONICS / CONTROL", 0.18f, "remote")
        put("ELECTRONICS / INPUT", 0.44f, "keyboard")
        put("ELECTRONICS / MOBILE", 0.15f, "cell phone")
        put("APPLIANCE / KITCHEN", 0.50f, "microwave")
        put("APPLIANCE / KITCHEN", 0.60f, "oven")
        put("APPLIANCE / KITCHEN", 0.28f, "toaster")
        put("FIXTURE / KITCHEN", 0.60f, "sink")
        put("APPLIANCE / KITCHEN", 1.80f, "refrigerator")
        put("OBJECT / MEDIA", 0.23f, "book")
        put("DECOR / TIME", 0.30f, "clock")
        put("DECOR / VESSEL", 0.30f, "vase")
        put("TOOL / CUTTING", 0.18f, "scissors")
        put("TOY / PLUSH", 0.35f, "teddy bear")
        put("APPLIANCE / GROOMING", 0.25f, "hair drier")
        put("GROOMING / ORAL", 0.19f, "toothbrush")
    }

    fun info(label: String): Info? = table[label]

    /**
     * Rough pinhole distance estimate: the object's typical size divided by the angle its
     * box subtends along whichever axis it spans the most. Returns meters, or NaN if unknown.
     */
    fun estimateDistanceM(label: String, boxW: Float, boxH: Float, fovX: Float, fovY: Float): Float {
        val size = table[label]?.typicalSizeM ?: return Float.NaN
        val spanX = 2f * tan(fovX / 2f) * boxW
        val spanY = 2f * tan(fovY / 2f) * boxH
        val span = max(spanX, spanY)
        if (span <= 1e-4f) return Float.NaN
        return (size / span).coerceIn(0.05f, 99f)
    }
}
