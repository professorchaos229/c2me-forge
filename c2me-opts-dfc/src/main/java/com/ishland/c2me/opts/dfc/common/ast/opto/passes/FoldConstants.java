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

package com.ishland.c2me.opts.dfc.common.ast.opto.passes;

import com.ishland.c2me.opts.dfc.common.ast.AstNode;
import com.ishland.c2me.opts.dfc.common.ast.AstTransformer;
import com.ishland.c2me.opts.dfc.common.ast.binary.AddNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.MaxNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.MaxShortNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.MinNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.MinShortNode;
import com.ishland.c2me.opts.dfc.common.ast.binary.MulNode;
import com.ishland.c2me.opts.dfc.common.ast.integration.lithostitched.misc.MixNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.CacheLikeNode;
import com.ishland.c2me.opts.dfc.common.ast.misc.ConstantNode;
import com.ishland.c2me.opts.dfc.common.ast.unary.*;
import com.ishland.c2me.opts.dfc.common.gen.jvm.util.ZeroUtils;
import net.minecraft.util.Mth;

public class FoldConstants implements AstTransformer {

    public static final FoldConstants INSTANCE = new FoldConstants();

    private FoldConstants() {
    }

    @Override
    public AstNode transform(AstNode astNode) {
        if (astNode instanceof AddNode addNode) {
                if (addNode.left instanceof ConstantNode c1 && addNode.right instanceof ConstantNode c2) {
                    return new ConstantNode(c1.getValue() + c2.getValue());
                }

                // TreeNormalization: const left
                if (addNode.left instanceof ConstantNode c && c.getValue() == 0.0 && !ZeroUtils.isPositiveZero(c.getValue())) {
                    return addNode.right;
                }

                return addNode;
            }
        if (astNode instanceof MulNode mulNode) {
                if (mulNode.left instanceof ConstantNode c1 && mulNode.right instanceof ConstantNode c2) {
                    return new ConstantNode(c1.getValue() * c2.getValue());
                }

                if (mulNode.left instanceof ConstantNode c && c.getValue() == 0.0) { // special case defined in vanilla
                    return new ConstantNode(0.0);
                }

                // TreeNormalization: const left
                if (mulNode.left instanceof ConstantNode c && c.getValue() == 1.0) {
                    return mulNode.right;
                }

                return mulNode;
            }
        if (astNode instanceof MaxNode maxNode) {
                if (maxNode.left instanceof ConstantNode c1 && maxNode.right instanceof ConstantNode c2) {
                    return new ConstantNode(Math.max(c1.getValue(), c2.getValue()));
                }

                return maxNode;
            }
        if (astNode instanceof MaxShortNode maxShortNode) {
                if (maxShortNode.left instanceof ConstantNode c1 && c1.getValue() >= maxShortNode.rightMax) {
                    return c1;
                }

                if (maxShortNode.left instanceof ConstantNode || maxShortNode.right instanceof ConstantNode) {
                    return new MaxNode(maxShortNode.left, maxShortNode.right);
                }

                return maxShortNode;
            }
        if (astNode instanceof MinNode minNode) {
                if (minNode.left instanceof ConstantNode c1 && minNode.right instanceof ConstantNode c2) {
                    return new ConstantNode(Math.min(c1.getValue(), c2.getValue()));
                }

                return minNode;
            }
        if (astNode instanceof MinShortNode minShortNode) {
                if (minShortNode.left instanceof ConstantNode c1 && c1.getValue() <= minShortNode.rightMin) {
                    return c1;
                }

                if (minShortNode.left instanceof ConstantNode || minShortNode.right instanceof ConstantNode) {
                    return new MinNode(minShortNode.left, minShortNode.right);
                }

                return minShortNode;
            }
        if (astNode instanceof MixNode mixNode) {
                if (mixNode.input instanceof ConstantNode c1 && mixNode.argument1 instanceof ConstantNode c2 && mixNode.argument2 instanceof ConstantNode c3) {
                    return new ConstantNode(c2.getValue() * (1.0 - c1.getValue()) + c3.getValue() * c1.getValue());
                }

                if (mixNode.input instanceof ConstantNode c1 && mixNode.argument1 instanceof ConstantNode c2) {
                    return new AddNode(new ConstantNode(c2.getValue() * (1.0 - c1.getValue())), new MulNode(c1, mixNode.argument2)); // TreeNormalization: const left for consistency
                }

                if (mixNode.input instanceof ConstantNode c1 && mixNode.argument2 instanceof ConstantNode c2) {
                    return new AddNode(new ConstantNode(c2.getValue() * c1.getValue()), new MulNode(new ConstantNode(1.0 - c1.getValue()), mixNode.argument1)); // TreeNormalization: const left for consistency
                }

                if (mixNode.input instanceof ConstantNode c1 && c1.getValue() <= 0.0) {
                    return mixNode.argument1;
                }

                if (mixNode.input instanceof ConstantNode c1 && c1.getValue() >= 1.0) {
                    return mixNode.argument2;
                }

                return mixNode;
            }
        if (astNode instanceof AbsNode absNode) {
                if (absNode.operand instanceof ConstantNode c) {
                    return new ConstantNode(Math.abs(c.getValue()));
                }

                return absNode;
            }
        if (astNode instanceof CeilNode ceilNode) {
                if (ceilNode.operand instanceof ConstantNode c) {
                    return new ConstantNode(Math.ceil(c.getValue()));
                }

                return ceilNode;
            }
        if (astNode instanceof CosNode cosNode) {
                if (cosNode.operand instanceof ConstantNode c) {
                    return new ConstantNode(Math.cos(c.getValue()));
                }

                return cosNode;
            }
        if (astNode instanceof CubeNode cubeNode) {
                if (cubeNode.operand instanceof ConstantNode c) {
                    return new ConstantNode(c.getValue() * c.getValue() * c.getValue());
                }

                return cubeNode;
            }
        if (astNode instanceof FloorNode floorNode) {
                if (floorNode.operand instanceof ConstantNode c) {
                    return new ConstantNode(Math.floor(c.getValue()));
                }

                return floorNode;
            }
        if (astNode instanceof NegMulNode negMulNode) {
                if (negMulNode.operand instanceof ConstantNode c) {
                    return new ConstantNode(c.getValue() > 0.0 ? c.getValue() : c.getValue() * negMulNode.negMul);
                }

                return negMulNode;
            }
        if (astNode instanceof SinNode sinNode) {
                if (sinNode.operand instanceof ConstantNode c) {
                    return new ConstantNode(Math.sin(c.getValue()));
                }

                return sinNode;
            }
        if (astNode instanceof SqrtNode sqrtNode) {
                if (sqrtNode.operand instanceof ConstantNode c) {
                    return new ConstantNode(Math.sqrt(c.getValue()));
                }

                return sqrtNode;
            }
        if (astNode instanceof SquareNode squareNode) {
                if (squareNode.operand instanceof ConstantNode c) {
                    return new ConstantNode(c.getValue() * c.getValue());
                }

                return squareNode;
            }
        if (astNode instanceof SqueezeNode squeezeNode) {
                if (squeezeNode.operand instanceof ConstantNode c) {
                    double v = Mth.clamp(c.getValue(), -1.0, 1.0);
                    return new ConstantNode(v / 2.0 - v * v * v / 24.0);
                }

                return squeezeNode;
            }
        if (astNode instanceof CacheLikeNode cacheLikeNode) {
                if (cacheLikeNode.getCacheLike().c2me$isActualCache() && cacheLikeNode.getDelegate() instanceof ConstantNode c) {
                    return c;
                }

                return cacheLikeNode;
            }
        return astNode;
    }

}
