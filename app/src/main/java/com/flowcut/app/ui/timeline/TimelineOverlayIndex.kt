package com.flowcut.app.ui.timeline

import com.flowcut.app.engine.LayerType
import com.flowcut.app.engine.OverlayItem

/**
 */
class TimelineOverlayIndex private constructor(
    val rowAPins: List<OverlayItem>,
    val pipItems: List<OverlayItem>,
    private val pipLanes: Array<List<OverlayItem>>,
    val activePipLaneCount: Int,
    val maxPipDurationUs: Long,
    private val singleLineTexts: Map<String, String>,
    private val audioDisplayLabels: Map<String, String>
) {



    }

    companion object {

        private fun formatAudioLabel(item: OverlayItem): String {
            }
        }

            val pipItems = ArrayList<OverlayItem>()
            val audioItems = ArrayList<OverlayItem>()
            val singleLineTexts = HashMap<String, String>()

                byId[item.id] = item
                }
                        pipItems.add(item)
                    }
                        audioItems.add(item)
                    }
                    }
                    }
                    }

            return TimelineOverlayIndex(
                rowAPins = rowAPins,
                pipItems = pipItems,
                audioItems = audioItems,
                singleLineTexts = singleLineTexts,
            )
        }
    }
}
