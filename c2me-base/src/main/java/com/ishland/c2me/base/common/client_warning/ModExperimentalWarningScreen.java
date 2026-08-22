/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2021-2026 ishland
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

package com.ishland.c2me.base.common.client_warning;

import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.layouts.GridLayout;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.LayoutSettings;
import net.minecraft.client.gui.layouts.FrameLayout;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.Component;

public class ModExperimentalWarningScreen extends Screen {

    private final Component MESSAGE = Component.literal("Be careful!\nThis version include features that are still under development. Your world might crash, break. Use at your own risk!");
    private final GridLayout grid = new GridLayout().setColumnSpacing(10).setRowSpacing(20);
    private final Runnable onClose;

    public ModExperimentalWarningScreen(Runnable onClose) {
        super(Component.literal("You are running a experimental version of C2ME").setStyle(Style.EMPTY.withBold(true)));
        this.onClose = onClose;
    }

    @Override
    protected void init() {
        super.init();
        GridLayout.Adder adder = this.grid.createAdder(2);
        LayoutSettings positioner = adder.copyPositioner().alignHorizontalCenter();
        adder.add(new StringWidget(this.title, this.textRenderer), 2, positioner);
        MultiLineTextWidget multilineTextWidget = adder.add(new MultiLineTextWidget(MESSAGE, this.textRenderer).setCentered(true), 2, positioner);
        multilineTextWidget.setMaxWidth(310);
        adder.add(Button.builder(CommonComponents.PROCEED, button -> this.onClose.run()).build(), 2, positioner);
        this.grid.forEachChild(this::addDrawableChild);
        this.grid.refreshPositions();
        this.initTabNavigation();
    }

    @Override
    protected void initTabNavigation() {
        FrameLayout.setPos(this.grid, 0, 0, this.width, this.height, 0.5F, 0.5F);
    }

    @Override
    public void close() {
        super.close();
        this.onClose.run();
    }
}
