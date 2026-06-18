/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.portal.sampleapp

import androidx.annotation.StringRes

enum class Effect(@StringRes val stringRes: Int) {
    NONE(R.string.effect_none),
    SPLIT_VERTICAL(R.string.effect_split_vertical),
    SPLIT_HORIZONTAL(R.string.effect_split_horizontal)
}

