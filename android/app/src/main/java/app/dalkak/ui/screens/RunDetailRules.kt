package app.dalkak.ui.screens

import app.dalkak.R
import app.dalkak.outbox.DeliveryView
import app.dalkak.ui.components.PresentedStep

/**
 * What a run screen says where "run again" is off. A run that an automatic trigger started cannot be run again with
 * the same trigger values (a re-run is a manual run); that is not "the macro file is missing".
 */
internal fun noRerunText(macroExists: Boolean): Int =
    if (macroExists) R.string.run_detail_auto_trigger else R.string.run_detail_missing_macro

/**
 * Queued requests whose step has no record on this screen (a run that was recovered after the app ended has no step
 * records): the screen lists them on their own, so what became of the request is never hidden.
 */
internal fun deliveriesWithoutStep(steps: List<PresentedStep>, deliveries: List<DeliveryView>): List<DeliveryView> =
    deliveries.filter { delivery -> steps.none { it.path == delivery.stepPath } }
