/* The DAC badges: flat drawings, live light. Black and gold = what Contour does itself (full, bluetooth); blue steel = people (community, sent, backed).
   Look chosen by the owner on 22.12.2026. <span class="dmk" data-k="full|bluetooth|community|sent|backed"><img ...></span>: one WebGL2 context draws
   every mark on a canvas over the picture; without WebGL2 or JavaScript the picture (docs/images/marks/) stays. The marks lean to the mouse, to the tilt
   of the phone and to the scroll, and turn like a coin when their card opens or when they are pressed. With reduced motion they stand still. */
(function(){
"use strict";
var ART={"full":{"shape":"<path d=\"M12.00 2.47L12.21 2.50L12.41 2.57L12.61 2.69L12.80 2.84L12.98 3.03L13.16 3.23L13.32 3.43L13.48 3.62L13.63 3.79L13.79 3.93L13.95 4.04L14.11 4.11L14.29 4.13L14.48 4.12L14.69 4.07L14.91 4.00L15.14 3.92L15.39 3.82L15.64 3.74L15.88 3.67L16.13 3.63L16.36 3.63L16.57 3.67L16.77 3.75L16.93 3.87L17.07 4.04L17.18 4.24L17.27 4.47L17.34 4.72L17.39 4.98L17.43 5.24L17.47 5.48L17.52 5.71L17.58 5.91L17.67 6.08L17.78 6.22L17.92 6.33L18.09 6.42L18.29 6.48L18.52 6.53L18.76 6.57L19.02 6.61L19.28 6.66L19.53 6.73L19.76 6.82L19.96 6.93L20.13 7.07L20.25 7.23L20.33 7.43L20.37 7.64L20.37 7.87L20.33 8.12L20.26 8.36L20.18 8.61L20.08 8.86L20.00 9.09L19.93 9.31L19.88 9.52L19.87 9.71L19.89 9.89L19.96 10.05L20.07 10.21L20.21 10.37L20.38 10.52L20.57 10.68L20.77 10.84L20.97 11.02L21.16 11.20L21.31 11.39L21.43 11.59L21.50 11.79L21.53 12.00L21.50 12.21L21.43 12.41L21.31 12.61L21.16 12.80L20.97 12.98L20.77 13.16L20.57 13.32L20.38 13.48L20.21 13.63L20.07 13.79L19.96 13.95L19.89 14.11L19.87 14.29L19.88 14.48L19.93 14.69L20.00 14.91L20.08 15.14L20.18 15.39L20.26 15.64L20.33 15.88L20.37 16.13L20.37 16.36L20.33 16.57L20.25 16.76L20.13 16.93L19.96 17.07L19.76 17.18L19.53 17.27L19.28 17.34L19.02 17.39L18.76 17.43L18.52 17.47L18.29 17.52L18.09 17.58L17.92 17.67L17.78 17.78L17.67 17.92L17.58 18.09L17.52 18.29L17.47 18.52L17.43 18.76L17.39 19.02L17.34 19.28L17.27 19.53L17.18 19.76L17.07 19.96L16.93 20.13L16.77 20.25L16.57 20.33L16.36 20.37L16.13 20.37L15.88 20.33L15.64 20.26L15.39 20.18L15.14 20.08L14.91 20.00L14.69 19.93L14.48 19.88L14.29 19.87L14.11 19.89L13.95 19.96L13.79 20.07L13.63 20.21L13.48 20.38L13.32 20.57L13.16 20.77L12.98 20.97L12.80 21.16L12.61 21.31L12.41 21.43L12.21 21.50L12.00 21.53L11.79 21.50L11.59 21.43L11.39 21.31L11.20 21.16L11.02 20.97L10.84 20.77L10.68 20.57L10.52 20.38L10.37 20.21L10.21 20.07L10.05 19.96L9.89 19.89L9.71 19.87L9.52 19.88L9.31 19.93L9.09 20.00L8.86 20.08L8.61 20.18L8.36 20.26L8.12 20.33L7.87 20.37L7.64 20.37L7.43 20.33L7.23 20.25L7.07 20.13L6.93 19.96L6.82 19.76L6.73 19.53L6.66 19.28L6.61 19.02L6.57 18.76L6.53 18.52L6.48 18.29L6.42 18.09L6.33 17.92L6.22 17.78L6.08 17.67L5.91 17.58L5.71 17.52L5.48 17.47L5.24 17.43L4.98 17.39L4.72 17.34L4.47 17.27L4.24 17.18L4.04 17.07L3.87 16.93L3.75 16.77L3.67 16.57L3.63 16.36L3.63 16.13L3.67 15.88L3.74 15.64L3.82 15.39L3.92 15.14L4.00 14.91L4.07 14.69L4.12 14.48L4.13 14.29L4.11 14.11L4.04 13.95L3.93 13.79L3.79 13.63L3.62 13.48L3.43 13.32L3.23 13.16L3.03 12.98L2.84 12.80L2.69 12.61L2.57 12.41L2.50 12.21L2.47 12.00L2.50 11.79L2.57 11.59L2.69 11.39L2.84 11.20L3.03 11.02L3.23 10.84L3.43 10.68L3.62 10.52L3.79 10.37L3.93 10.21L4.04 10.05L4.11 9.89L4.13 9.71L4.12 9.52L4.07 9.31L4.00 9.09L3.92 8.86L3.82 8.61L3.74 8.36L3.67 8.12L3.63 7.87L3.63 7.64L3.67 7.43L3.75 7.23L3.87 7.07L4.04 6.93L4.24 6.82L4.47 6.73L4.72 6.66L4.98 6.61L5.24 6.57L5.48 6.53L5.71 6.48L5.91 6.42L6.08 6.33L6.22 6.22L6.33 6.08L6.42 5.91L6.48 5.71L6.53 5.48L6.57 5.24L6.61 4.98L6.66 4.72L6.73 4.47L6.82 4.24L6.93 4.04L7.07 3.87L7.23 3.75L7.43 3.67L7.64 3.63L7.87 3.63L8.12 3.67L8.36 3.74L8.61 3.82L8.86 3.92L9.09 4.00L9.31 4.07L9.52 4.12L9.71 4.13L9.89 4.11L10.05 4.04L10.21 3.93L10.37 3.79L10.52 3.62L10.68 3.43L10.84 3.23L11.02 3.03L11.20 2.84L11.39 2.69L11.59 2.57L11.79 2.50Z\"/>","out":"<g stroke=\"#000\" stroke-width=\"3.4\" stroke-linejoin=\"round\"><path d=\"M12.00 2.47L12.21 2.50L12.41 2.57L12.61 2.69L12.80 2.84L12.98 3.03L13.16 3.23L13.32 3.43L13.48 3.62L13.63 3.79L13.79 3.93L13.95 4.04L14.11 4.11L14.29 4.13L14.48 4.12L14.69 4.07L14.91 4.00L15.14 3.92L15.39 3.82L15.64 3.74L15.88 3.67L16.13 3.63L16.36 3.63L16.57 3.67L16.77 3.75L16.93 3.87L17.07 4.04L17.18 4.24L17.27 4.47L17.34 4.72L17.39 4.98L17.43 5.24L17.47 5.48L17.52 5.71L17.58 5.91L17.67 6.08L17.78 6.22L17.92 6.33L18.09 6.42L18.29 6.48L18.52 6.53L18.76 6.57L19.02 6.61L19.28 6.66L19.53 6.73L19.76 6.82L19.96 6.93L20.13 7.07L20.25 7.23L20.33 7.43L20.37 7.64L20.37 7.87L20.33 8.12L20.26 8.36L20.18 8.61L20.08 8.86L20.00 9.09L19.93 9.31L19.88 9.52L19.87 9.71L19.89 9.89L19.96 10.05L20.07 10.21L20.21 10.37L20.38 10.52L20.57 10.68L20.77 10.84L20.97 11.02L21.16 11.20L21.31 11.39L21.43 11.59L21.50 11.79L21.53 12.00L21.50 12.21L21.43 12.41L21.31 12.61L21.16 12.80L20.97 12.98L20.77 13.16L20.57 13.32L20.38 13.48L20.21 13.63L20.07 13.79L19.96 13.95L19.89 14.11L19.87 14.29L19.88 14.48L19.93 14.69L20.00 14.91L20.08 15.14L20.18 15.39L20.26 15.64L20.33 15.88L20.37 16.13L20.37 16.36L20.33 16.57L20.25 16.76L20.13 16.93L19.96 17.07L19.76 17.18L19.53 17.27L19.28 17.34L19.02 17.39L18.76 17.43L18.52 17.47L18.29 17.52L18.09 17.58L17.92 17.67L17.78 17.78L17.67 17.92L17.58 18.09L17.52 18.29L17.47 18.52L17.43 18.76L17.39 19.02L17.34 19.28L17.27 19.53L17.18 19.76L17.07 19.96L16.93 20.13L16.77 20.25L16.57 20.33L16.36 20.37L16.13 20.37L15.88 20.33L15.64 20.26L15.39 20.18L15.14 20.08L14.91 20.00L14.69 19.93L14.48 19.88L14.29 19.87L14.11 19.89L13.95 19.96L13.79 20.07L13.63 20.21L13.48 20.38L13.32 20.57L13.16 20.77L12.98 20.97L12.80 21.16L12.61 21.31L12.41 21.43L12.21 21.50L12.00 21.53L11.79 21.50L11.59 21.43L11.39 21.31L11.20 21.16L11.02 20.97L10.84 20.77L10.68 20.57L10.52 20.38L10.37 20.21L10.21 20.07L10.05 19.96L9.89 19.89L9.71 19.87L9.52 19.88L9.31 19.93L9.09 20.00L8.86 20.08L8.61 20.18L8.36 20.26L8.12 20.33L7.87 20.37L7.64 20.37L7.43 20.33L7.23 20.25L7.07 20.13L6.93 19.96L6.82 19.76L6.73 19.53L6.66 19.28L6.61 19.02L6.57 18.76L6.53 18.52L6.48 18.29L6.42 18.09L6.33 17.92L6.22 17.78L6.08 17.67L5.91 17.58L5.71 17.52L5.48 17.47L5.24 17.43L4.98 17.39L4.72 17.34L4.47 17.27L4.24 17.18L4.04 17.07L3.87 16.93L3.75 16.77L3.67 16.57L3.63 16.36L3.63 16.13L3.67 15.88L3.74 15.64L3.82 15.39L3.92 15.14L4.00 14.91L4.07 14.69L4.12 14.48L4.13 14.29L4.11 14.11L4.04 13.95L3.93 13.79L3.79 13.63L3.62 13.48L3.43 13.32L3.23 13.16L3.03 12.98L2.84 12.80L2.69 12.61L2.57 12.41L2.50 12.21L2.47 12.00L2.50 11.79L2.57 11.59L2.69 11.39L2.84 11.20L3.03 11.02L3.23 10.84L3.43 10.68L3.62 10.52L3.79 10.37L3.93 10.21L4.04 10.05L4.11 9.89L4.13 9.71L4.12 9.52L4.07 9.31L4.00 9.09L3.92 8.86L3.82 8.61L3.74 8.36L3.67 8.12L3.63 7.87L3.63 7.64L3.67 7.43L3.75 7.23L3.87 7.07L4.04 6.93L4.24 6.82L4.47 6.73L4.72 6.66L4.98 6.61L5.24 6.57L5.48 6.53L5.71 6.48L5.91 6.42L6.08 6.33L6.22 6.22L6.33 6.08L6.42 5.91L6.48 5.71L6.53 5.48L6.57 5.24L6.61 4.98L6.66 4.72L6.73 4.47L6.82 4.24L6.93 4.04L7.07 3.87L7.23 3.75L7.43 3.67L7.64 3.63L7.87 3.63L8.12 3.67L8.36 3.74L8.61 3.82L8.86 3.92L9.09 4.00L9.31 4.07L9.52 4.12L9.71 4.13L9.89 4.11L10.05 4.04L10.21 3.93L10.37 3.79L10.52 3.62L10.68 3.43L10.84 3.23L11.02 3.03L11.20 2.84L11.39 2.69L11.59 2.57L11.79 2.50Z\"/></g>","glyph":"<path fill=\"none\" stroke=\"#000\" stroke-width=\"2.7\" stroke-linecap=\"round\" stroke-linejoin=\"round\" d=\"M7.350 12.350l3.200 3.250 6.100-6.750\"/>","core":"<g stroke=\"#000\" stroke-width=\"2.50\" stroke-linejoin=\"round\"><path d=\"M12.00 2.47L12.21 2.50L12.41 2.57L12.61 2.69L12.80 2.84L12.98 3.03L13.16 3.23L13.32 3.43L13.48 3.62L13.63 3.79L13.79 3.93L13.95 4.04L14.11 4.11L14.29 4.13L14.48 4.12L14.69 4.07L14.91 4.00L15.14 3.92L15.39 3.82L15.64 3.74L15.88 3.67L16.13 3.63L16.36 3.63L16.57 3.67L16.77 3.75L16.93 3.87L17.07 4.04L17.18 4.24L17.27 4.47L17.34 4.72L17.39 4.98L17.43 5.24L17.47 5.48L17.52 5.71L17.58 5.91L17.67 6.08L17.78 6.22L17.92 6.33L18.09 6.42L18.29 6.48L18.52 6.53L18.76 6.57L19.02 6.61L19.28 6.66L19.53 6.73L19.76 6.82L19.96 6.93L20.13 7.07L20.25 7.23L20.33 7.43L20.37 7.64L20.37 7.87L20.33 8.12L20.26 8.36L20.18 8.61L20.08 8.86L20.00 9.09L19.93 9.31L19.88 9.52L19.87 9.71L19.89 9.89L19.96 10.05L20.07 10.21L20.21 10.37L20.38 10.52L20.57 10.68L20.77 10.84L20.97 11.02L21.16 11.20L21.31 11.39L21.43 11.59L21.50 11.79L21.53 12.00L21.50 12.21L21.43 12.41L21.31 12.61L21.16 12.80L20.97 12.98L20.77 13.16L20.57 13.32L20.38 13.48L20.21 13.63L20.07 13.79L19.96 13.95L19.89 14.11L19.87 14.29L19.88 14.48L19.93 14.69L20.00 14.91L20.08 15.14L20.18 15.39L20.26 15.64L20.33 15.88L20.37 16.13L20.37 16.36L20.33 16.57L20.25 16.76L20.13 16.93L19.96 17.07L19.76 17.18L19.53 17.27L19.28 17.34L19.02 17.39L18.76 17.43L18.52 17.47L18.29 17.52L18.09 17.58L17.92 17.67L17.78 17.78L17.67 17.92L17.58 18.09L17.52 18.29L17.47 18.52L17.43 18.76L17.39 19.02L17.34 19.28L17.27 19.53L17.18 19.76L17.07 19.96L16.93 20.13L16.77 20.25L16.57 20.33L16.36 20.37L16.13 20.37L15.88 20.33L15.64 20.26L15.39 20.18L15.14 20.08L14.91 20.00L14.69 19.93L14.48 19.88L14.29 19.87L14.11 19.89L13.95 19.96L13.79 20.07L13.63 20.21L13.48 20.38L13.32 20.57L13.16 20.77L12.98 20.97L12.80 21.16L12.61 21.31L12.41 21.43L12.21 21.50L12.00 21.53L11.79 21.50L11.59 21.43L11.39 21.31L11.20 21.16L11.02 20.97L10.84 20.77L10.68 20.57L10.52 20.38L10.37 20.21L10.21 20.07L10.05 19.96L9.89 19.89L9.71 19.87L9.52 19.88L9.31 19.93L9.09 20.00L8.86 20.08L8.61 20.18L8.36 20.26L8.12 20.33L7.87 20.37L7.64 20.37L7.43 20.33L7.23 20.25L7.07 20.13L6.93 19.96L6.82 19.76L6.73 19.53L6.66 19.28L6.61 19.02L6.57 18.76L6.53 18.52L6.48 18.29L6.42 18.09L6.33 17.92L6.22 17.78L6.08 17.67L5.91 17.58L5.71 17.52L5.48 17.47L5.24 17.43L4.98 17.39L4.72 17.34L4.47 17.27L4.24 17.18L4.04 17.07L3.87 16.93L3.75 16.77L3.67 16.57L3.63 16.36L3.63 16.13L3.67 15.88L3.74 15.64L3.82 15.39L3.92 15.14L4.00 14.91L4.07 14.69L4.12 14.48L4.13 14.29L4.11 14.11L4.04 13.95L3.93 13.79L3.79 13.63L3.62 13.48L3.43 13.32L3.23 13.16L3.03 12.98L2.84 12.80L2.69 12.61L2.57 12.41L2.50 12.21L2.47 12.00L2.50 11.79L2.57 11.59L2.69 11.39L2.84 11.20L3.03 11.02L3.23 10.84L3.43 10.68L3.62 10.52L3.79 10.37L3.93 10.21L4.04 10.05L4.11 9.89L4.13 9.71L4.12 9.52L4.07 9.31L4.00 9.09L3.92 8.86L3.82 8.61L3.74 8.36L3.67 8.12L3.63 7.87L3.63 7.64L3.67 7.43L3.75 7.23L3.87 7.07L4.04 6.93L4.24 6.82L4.47 6.73L4.72 6.66L4.98 6.61L5.24 6.57L5.48 6.53L5.71 6.48L5.91 6.42L6.08 6.33L6.22 6.22L6.33 6.08L6.42 5.91L6.48 5.71L6.53 5.48L6.57 5.24L6.61 4.98L6.66 4.72L6.73 4.47L6.82 4.24L6.93 4.04L7.07 3.87L7.23 3.75L7.43 3.67L7.64 3.63L7.87 3.63L8.12 3.67L8.36 3.74L8.61 3.82L8.86 3.92L9.09 4.00L9.31 4.07L9.52 4.12L9.71 4.13L9.89 4.11L10.05 4.04L10.21 3.93L10.37 3.79L10.52 3.62L10.68 3.43L10.84 3.23L11.02 3.03L11.20 2.84L11.39 2.69L11.59 2.57L11.79 2.50Z\"/></g>"},"bluetooth":{"shape":"<path d=\"M12.00 2.47L12.21 2.50L12.41 2.57L12.61 2.69L12.80 2.84L12.98 3.03L13.16 3.23L13.32 3.43L13.48 3.62L13.63 3.79L13.79 3.93L13.95 4.04L14.11 4.11L14.29 4.13L14.48 4.12L14.69 4.07L14.91 4.00L15.14 3.92L15.39 3.82L15.64 3.74L15.88 3.67L16.13 3.63L16.36 3.63L16.57 3.67L16.77 3.75L16.93 3.87L17.07 4.04L17.18 4.24L17.27 4.47L17.34 4.72L17.39 4.98L17.43 5.24L17.47 5.48L17.52 5.71L17.58 5.91L17.67 6.08L17.78 6.22L17.92 6.33L18.09 6.42L18.29 6.48L18.52 6.53L18.76 6.57L19.02 6.61L19.28 6.66L19.53 6.73L19.76 6.82L19.96 6.93L20.13 7.07L20.25 7.23L20.33 7.43L20.37 7.64L20.37 7.87L20.33 8.12L20.26 8.36L20.18 8.61L20.08 8.86L20.00 9.09L19.93 9.31L19.88 9.52L19.87 9.71L19.89 9.89L19.96 10.05L20.07 10.21L20.21 10.37L20.38 10.52L20.57 10.68L20.77 10.84L20.97 11.02L21.16 11.20L21.31 11.39L21.43 11.59L21.50 11.79L21.53 12.00L21.50 12.21L21.43 12.41L21.31 12.61L21.16 12.80L20.97 12.98L20.77 13.16L20.57 13.32L20.38 13.48L20.21 13.63L20.07 13.79L19.96 13.95L19.89 14.11L19.87 14.29L19.88 14.48L19.93 14.69L20.00 14.91L20.08 15.14L20.18 15.39L20.26 15.64L20.33 15.88L20.37 16.13L20.37 16.36L20.33 16.57L20.25 16.76L20.13 16.93L19.96 17.07L19.76 17.18L19.53 17.27L19.28 17.34L19.02 17.39L18.76 17.43L18.52 17.47L18.29 17.52L18.09 17.58L17.92 17.67L17.78 17.78L17.67 17.92L17.58 18.09L17.52 18.29L17.47 18.52L17.43 18.76L17.39 19.02L17.34 19.28L17.27 19.53L17.18 19.76L17.07 19.96L16.93 20.13L16.77 20.25L16.57 20.33L16.36 20.37L16.13 20.37L15.88 20.33L15.64 20.26L15.39 20.18L15.14 20.08L14.91 20.00L14.69 19.93L14.48 19.88L14.29 19.87L14.11 19.89L13.95 19.96L13.79 20.07L13.63 20.21L13.48 20.38L13.32 20.57L13.16 20.77L12.98 20.97L12.80 21.16L12.61 21.31L12.41 21.43L12.21 21.50L12.00 21.53L11.79 21.50L11.59 21.43L11.39 21.31L11.20 21.16L11.02 20.97L10.84 20.77L10.68 20.57L10.52 20.38L10.37 20.21L10.21 20.07L10.05 19.96L9.89 19.89L9.71 19.87L9.52 19.88L9.31 19.93L9.09 20.00L8.86 20.08L8.61 20.18L8.36 20.26L8.12 20.33L7.87 20.37L7.64 20.37L7.43 20.33L7.23 20.25L7.07 20.13L6.93 19.96L6.82 19.76L6.73 19.53L6.66 19.28L6.61 19.02L6.57 18.76L6.53 18.52L6.48 18.29L6.42 18.09L6.33 17.92L6.22 17.78L6.08 17.67L5.91 17.58L5.71 17.52L5.48 17.47L5.24 17.43L4.98 17.39L4.72 17.34L4.47 17.27L4.24 17.18L4.04 17.07L3.87 16.93L3.75 16.77L3.67 16.57L3.63 16.36L3.63 16.13L3.67 15.88L3.74 15.64L3.82 15.39L3.92 15.14L4.00 14.91L4.07 14.69L4.12 14.48L4.13 14.29L4.11 14.11L4.04 13.95L3.93 13.79L3.79 13.63L3.62 13.48L3.43 13.32L3.23 13.16L3.03 12.98L2.84 12.80L2.69 12.61L2.57 12.41L2.50 12.21L2.47 12.00L2.50 11.79L2.57 11.59L2.69 11.39L2.84 11.20L3.03 11.02L3.23 10.84L3.43 10.68L3.62 10.52L3.79 10.37L3.93 10.21L4.04 10.05L4.11 9.89L4.13 9.71L4.12 9.52L4.07 9.31L4.00 9.09L3.92 8.86L3.82 8.61L3.74 8.36L3.67 8.12L3.63 7.87L3.63 7.64L3.67 7.43L3.75 7.23L3.87 7.07L4.04 6.93L4.24 6.82L4.47 6.73L4.72 6.66L4.98 6.61L5.24 6.57L5.48 6.53L5.71 6.48L5.91 6.42L6.08 6.33L6.22 6.22L6.33 6.08L6.42 5.91L6.48 5.71L6.53 5.48L6.57 5.24L6.61 4.98L6.66 4.72L6.73 4.47L6.82 4.24L6.93 4.04L7.07 3.87L7.23 3.75L7.43 3.67L7.64 3.63L7.87 3.63L8.12 3.67L8.36 3.74L8.61 3.82L8.86 3.92L9.09 4.00L9.31 4.07L9.52 4.12L9.71 4.13L9.89 4.11L10.05 4.04L10.21 3.93L10.37 3.79L10.52 3.62L10.68 3.43L10.84 3.23L11.02 3.03L11.20 2.84L11.39 2.69L11.59 2.57L11.79 2.50Z\"/>","out":"<g stroke=\"#000\" stroke-width=\"3.4\" stroke-linejoin=\"round\"><path d=\"M12.00 2.47L12.21 2.50L12.41 2.57L12.61 2.69L12.80 2.84L12.98 3.03L13.16 3.23L13.32 3.43L13.48 3.62L13.63 3.79L13.79 3.93L13.95 4.04L14.11 4.11L14.29 4.13L14.48 4.12L14.69 4.07L14.91 4.00L15.14 3.92L15.39 3.82L15.64 3.74L15.88 3.67L16.13 3.63L16.36 3.63L16.57 3.67L16.77 3.75L16.93 3.87L17.07 4.04L17.18 4.24L17.27 4.47L17.34 4.72L17.39 4.98L17.43 5.24L17.47 5.48L17.52 5.71L17.58 5.91L17.67 6.08L17.78 6.22L17.92 6.33L18.09 6.42L18.29 6.48L18.52 6.53L18.76 6.57L19.02 6.61L19.28 6.66L19.53 6.73L19.76 6.82L19.96 6.93L20.13 7.07L20.25 7.23L20.33 7.43L20.37 7.64L20.37 7.87L20.33 8.12L20.26 8.36L20.18 8.61L20.08 8.86L20.00 9.09L19.93 9.31L19.88 9.52L19.87 9.71L19.89 9.89L19.96 10.05L20.07 10.21L20.21 10.37L20.38 10.52L20.57 10.68L20.77 10.84L20.97 11.02L21.16 11.20L21.31 11.39L21.43 11.59L21.50 11.79L21.53 12.00L21.50 12.21L21.43 12.41L21.31 12.61L21.16 12.80L20.97 12.98L20.77 13.16L20.57 13.32L20.38 13.48L20.21 13.63L20.07 13.79L19.96 13.95L19.89 14.11L19.87 14.29L19.88 14.48L19.93 14.69L20.00 14.91L20.08 15.14L20.18 15.39L20.26 15.64L20.33 15.88L20.37 16.13L20.37 16.36L20.33 16.57L20.25 16.76L20.13 16.93L19.96 17.07L19.76 17.18L19.53 17.27L19.28 17.34L19.02 17.39L18.76 17.43L18.52 17.47L18.29 17.52L18.09 17.58L17.92 17.67L17.78 17.78L17.67 17.92L17.58 18.09L17.52 18.29L17.47 18.52L17.43 18.76L17.39 19.02L17.34 19.28L17.27 19.53L17.18 19.76L17.07 19.96L16.93 20.13L16.77 20.25L16.57 20.33L16.36 20.37L16.13 20.37L15.88 20.33L15.64 20.26L15.39 20.18L15.14 20.08L14.91 20.00L14.69 19.93L14.48 19.88L14.29 19.87L14.11 19.89L13.95 19.96L13.79 20.07L13.63 20.21L13.48 20.38L13.32 20.57L13.16 20.77L12.98 20.97L12.80 21.16L12.61 21.31L12.41 21.43L12.21 21.50L12.00 21.53L11.79 21.50L11.59 21.43L11.39 21.31L11.20 21.16L11.02 20.97L10.84 20.77L10.68 20.57L10.52 20.38L10.37 20.21L10.21 20.07L10.05 19.96L9.89 19.89L9.71 19.87L9.52 19.88L9.31 19.93L9.09 20.00L8.86 20.08L8.61 20.18L8.36 20.26L8.12 20.33L7.87 20.37L7.64 20.37L7.43 20.33L7.23 20.25L7.07 20.13L6.93 19.96L6.82 19.76L6.73 19.53L6.66 19.28L6.61 19.02L6.57 18.76L6.53 18.52L6.48 18.29L6.42 18.09L6.33 17.92L6.22 17.78L6.08 17.67L5.91 17.58L5.71 17.52L5.48 17.47L5.24 17.43L4.98 17.39L4.72 17.34L4.47 17.27L4.24 17.18L4.04 17.07L3.87 16.93L3.75 16.77L3.67 16.57L3.63 16.36L3.63 16.13L3.67 15.88L3.74 15.64L3.82 15.39L3.92 15.14L4.00 14.91L4.07 14.69L4.12 14.48L4.13 14.29L4.11 14.11L4.04 13.95L3.93 13.79L3.79 13.63L3.62 13.48L3.43 13.32L3.23 13.16L3.03 12.98L2.84 12.80L2.69 12.61L2.57 12.41L2.50 12.21L2.47 12.00L2.50 11.79L2.57 11.59L2.69 11.39L2.84 11.20L3.03 11.02L3.23 10.84L3.43 10.68L3.62 10.52L3.79 10.37L3.93 10.21L4.04 10.05L4.11 9.89L4.13 9.71L4.12 9.52L4.07 9.31L4.00 9.09L3.92 8.86L3.82 8.61L3.74 8.36L3.67 8.12L3.63 7.87L3.63 7.64L3.67 7.43L3.75 7.23L3.87 7.07L4.04 6.93L4.24 6.82L4.47 6.73L4.72 6.66L4.98 6.61L5.24 6.57L5.48 6.53L5.71 6.48L5.91 6.42L6.08 6.33L6.22 6.22L6.33 6.08L6.42 5.91L6.48 5.71L6.53 5.48L6.57 5.24L6.61 4.98L6.66 4.72L6.73 4.47L6.82 4.24L6.93 4.04L7.07 3.87L7.23 3.75L7.43 3.67L7.64 3.63L7.87 3.63L8.12 3.67L8.36 3.74L8.61 3.82L8.86 3.92L9.09 4.00L9.31 4.07L9.52 4.12L9.71 4.13L9.89 4.11L10.05 4.04L10.21 3.93L10.37 3.79L10.52 3.62L10.68 3.43L10.84 3.23L11.02 3.03L11.20 2.84L11.39 2.69L11.59 2.57L11.79 2.50Z\"/></g>","glyph":"<path fill=\"none\" stroke=\"#000\" stroke-width=\"1.7\" stroke-linecap=\"round\" stroke-linejoin=\"round\" d=\"M8.550 9L15.450 15L12 18.050L12 5.950L15.450 9L8.550 15\"/>","core":"<g stroke=\"#000\" stroke-width=\"2.50\" stroke-linejoin=\"round\"><path d=\"M12.00 2.47L12.21 2.50L12.41 2.57L12.61 2.69L12.80 2.84L12.98 3.03L13.16 3.23L13.32 3.43L13.48 3.62L13.63 3.79L13.79 3.93L13.95 4.04L14.11 4.11L14.29 4.13L14.48 4.12L14.69 4.07L14.91 4.00L15.14 3.92L15.39 3.82L15.64 3.74L15.88 3.67L16.13 3.63L16.36 3.63L16.57 3.67L16.77 3.75L16.93 3.87L17.07 4.04L17.18 4.24L17.27 4.47L17.34 4.72L17.39 4.98L17.43 5.24L17.47 5.48L17.52 5.71L17.58 5.91L17.67 6.08L17.78 6.22L17.92 6.33L18.09 6.42L18.29 6.48L18.52 6.53L18.76 6.57L19.02 6.61L19.28 6.66L19.53 6.73L19.76 6.82L19.96 6.93L20.13 7.07L20.25 7.23L20.33 7.43L20.37 7.64L20.37 7.87L20.33 8.12L20.26 8.36L20.18 8.61L20.08 8.86L20.00 9.09L19.93 9.31L19.88 9.52L19.87 9.71L19.89 9.89L19.96 10.05L20.07 10.21L20.21 10.37L20.38 10.52L20.57 10.68L20.77 10.84L20.97 11.02L21.16 11.20L21.31 11.39L21.43 11.59L21.50 11.79L21.53 12.00L21.50 12.21L21.43 12.41L21.31 12.61L21.16 12.80L20.97 12.98L20.77 13.16L20.57 13.32L20.38 13.48L20.21 13.63L20.07 13.79L19.96 13.95L19.89 14.11L19.87 14.29L19.88 14.48L19.93 14.69L20.00 14.91L20.08 15.14L20.18 15.39L20.26 15.64L20.33 15.88L20.37 16.13L20.37 16.36L20.33 16.57L20.25 16.76L20.13 16.93L19.96 17.07L19.76 17.18L19.53 17.27L19.28 17.34L19.02 17.39L18.76 17.43L18.52 17.47L18.29 17.52L18.09 17.58L17.92 17.67L17.78 17.78L17.67 17.92L17.58 18.09L17.52 18.29L17.47 18.52L17.43 18.76L17.39 19.02L17.34 19.28L17.27 19.53L17.18 19.76L17.07 19.96L16.93 20.13L16.77 20.25L16.57 20.33L16.36 20.37L16.13 20.37L15.88 20.33L15.64 20.26L15.39 20.18L15.14 20.08L14.91 20.00L14.69 19.93L14.48 19.88L14.29 19.87L14.11 19.89L13.95 19.96L13.79 20.07L13.63 20.21L13.48 20.38L13.32 20.57L13.16 20.77L12.98 20.97L12.80 21.16L12.61 21.31L12.41 21.43L12.21 21.50L12.00 21.53L11.79 21.50L11.59 21.43L11.39 21.31L11.20 21.16L11.02 20.97L10.84 20.77L10.68 20.57L10.52 20.38L10.37 20.21L10.21 20.07L10.05 19.96L9.89 19.89L9.71 19.87L9.52 19.88L9.31 19.93L9.09 20.00L8.86 20.08L8.61 20.18L8.36 20.26L8.12 20.33L7.87 20.37L7.64 20.37L7.43 20.33L7.23 20.25L7.07 20.13L6.93 19.96L6.82 19.76L6.73 19.53L6.66 19.28L6.61 19.02L6.57 18.76L6.53 18.52L6.48 18.29L6.42 18.09L6.33 17.92L6.22 17.78L6.08 17.67L5.91 17.58L5.71 17.52L5.48 17.47L5.24 17.43L4.98 17.39L4.72 17.34L4.47 17.27L4.24 17.18L4.04 17.07L3.87 16.93L3.75 16.77L3.67 16.57L3.63 16.36L3.63 16.13L3.67 15.88L3.74 15.64L3.82 15.39L3.92 15.14L4.00 14.91L4.07 14.69L4.12 14.48L4.13 14.29L4.11 14.11L4.04 13.95L3.93 13.79L3.79 13.63L3.62 13.48L3.43 13.32L3.23 13.16L3.03 12.98L2.84 12.80L2.69 12.61L2.57 12.41L2.50 12.21L2.47 12.00L2.50 11.79L2.57 11.59L2.69 11.39L2.84 11.20L3.03 11.02L3.23 10.84L3.43 10.68L3.62 10.52L3.79 10.37L3.93 10.21L4.04 10.05L4.11 9.89L4.13 9.71L4.12 9.52L4.07 9.31L4.00 9.09L3.92 8.86L3.82 8.61L3.74 8.36L3.67 8.12L3.63 7.87L3.63 7.64L3.67 7.43L3.75 7.23L3.87 7.07L4.04 6.93L4.24 6.82L4.47 6.73L4.72 6.66L4.98 6.61L5.24 6.57L5.48 6.53L5.71 6.48L5.91 6.42L6.08 6.33L6.22 6.22L6.33 6.08L6.42 5.91L6.48 5.71L6.53 5.48L6.57 5.24L6.61 4.98L6.66 4.72L6.73 4.47L6.82 4.24L6.93 4.04L7.07 3.87L7.23 3.75L7.43 3.67L7.64 3.63L7.87 3.63L8.12 3.67L8.36 3.74L8.61 3.82L8.86 3.92L9.09 4.00L9.31 4.07L9.52 4.12L9.71 4.13L9.89 4.11L10.05 4.04L10.21 3.93L10.37 3.79L10.52 3.62L10.68 3.43L10.84 3.23L11.02 3.03L11.20 2.84L11.39 2.69L11.59 2.57L11.79 2.50Z\"/></g>"},"community":{"shape":"<circle cx=\"12\" cy=\"12\" r=\"9.850\"/>","out":"<g stroke=\"#000\" stroke-width=\"2.6\" stroke-linejoin=\"round\"><circle cx=\"12\" cy=\"12\" r=\"9.850\"/></g>","glyph":"<g transform=\"translate(12 12.300) scale(.92) translate(-12 -12.900)\"><circle cx=\"12\" cy=\"8.850\" r=\"2.750\"/><path d=\"M6.950 17.500c0-3.050 1.950-4.900 5.050-4.900s5.050 1.850 5.050 4.900c0 .6-.4 1-1 1H7.950c-.6 0-1-.4-1-1z\"/><circle cx=\"6.150\" cy=\"10.450\" r=\"1.850\"/><path d=\"M6.200 13.150c-1.900 0-3.100 1.150-3.200 3 0 .45.300.75.750.75h2.150c.1-1.300.55-2.400 1.400-3.350-.35-.25-.7-.4-1.100-.4z\"/><g transform=\"translate(24 0) scale(-1 1)\"><circle cx=\"6.150\" cy=\"10.450\" r=\"1.850\"/><path d=\"M6.200 13.150c-1.900 0-3.100 1.150-3.200 3 0 .45.300.75.750.75h2.150c.1-1.300.55-2.400 1.400-3.350-.35-.25-.7-.4-1.100-.4z\"/></g></g>","core":"<g stroke=\"#000\" stroke-width=\"1.70\" stroke-linejoin=\"round\"><circle cx=\"12\" cy=\"12\" r=\"9.850\"/></g>"},"sent":{"shape":"<path d=\"M12.00 10.08C11.45 10.08 7.40 7.05 7.40 4.29C7.40 2.72 8.55 1.62 9.88 1.62C10.80 1.62 11.59 2.12 12.00 2.91C12.41 2.12 13.20 1.62 14.12 1.62C15.45 1.62 16.60 2.72 16.60 4.29C16.60 7.05 12.55 10.08 12.00 10.08Z\"/><rect x=\"2.500\" y=\"8.700\" width=\"19\" height=\"4.900\" rx=\"1.400\"/><path d=\"M4.200 12.600h15.600v7.100a2.100 2.100 0 0 1-2.100 2.100H6.300a2.100 2.100 0 0 1-2.100-2.100z\"/>","out":"<g stroke=\"#000\" stroke-width=\"2.4\" stroke-linejoin=\"round\"><path d=\"M12.00 10.08C11.45 10.08 7.40 7.05 7.40 4.29C7.40 2.72 8.55 1.62 9.88 1.62C10.80 1.62 11.59 2.12 12.00 2.91C12.41 2.12 13.20 1.62 14.12 1.62C15.45 1.62 16.60 2.72 16.60 4.29C16.60 7.05 12.55 10.08 12.00 10.08Z\"/><rect x=\"2.500\" y=\"8.700\" width=\"19\" height=\"4.900\" rx=\"1.400\"/><path d=\"M4.200 12.600h15.600v7.100a2.100 2.100 0 0 1-2.100 2.100H6.300a2.100 2.100 0 0 1-2.100-2.100z\"/></g>","glyph":"<path d=\"M12.00 8.23C11.67 8.23 9.25 6.42 9.25 4.77C9.25 3.83 9.94 3.17 10.73 3.17C11.29 3.17 11.75 3.47 12.00 3.94C12.25 3.47 12.71 3.17 13.27 3.17C14.06 3.17 14.75 3.83 14.75 4.77C14.75 6.42 12.33 8.23 12.00 8.23Z\"/><path d=\"M10.550 9.500h2.900v3.150h-2.900zM10.550 14.500h2.900v7.300h-2.900z\"/><rect x=\"4.200\" y=\"13.250\" width=\"15.600\" height=\".95\"/>","core":"<g stroke=\"#000\" stroke-width=\"1.50\" stroke-linejoin=\"round\"><path d=\"M12.00 10.08C11.45 10.08 7.40 7.05 7.40 4.29C7.40 2.72 8.55 1.62 9.88 1.62C10.80 1.62 11.59 2.12 12.00 2.91C12.41 2.12 13.20 1.62 14.12 1.62C15.45 1.62 16.60 2.72 16.60 4.29C16.60 7.05 12.55 10.08 12.00 10.08Z\"/><rect x=\"2.500\" y=\"8.700\" width=\"19\" height=\"4.900\" rx=\"1.400\"/><path d=\"M4.200 12.600h15.600v7.100a2.100 2.100 0 0 1-2.100 2.100H6.300a2.100 2.100 0 0 1-2.100-2.100z\"/></g>"},"backed":{"shape":"<path fill-rule=\"evenodd\" d=\"M3.700 4.700h11.700c.9 0 1.500.6 1.500 1.500v.8h1.200a4.400 4.400 0 0 1 0 8.800h-1.700c-1.100 2.400-3.400 4-6.200 4H9.100c-4.100 0-6.800-2.800-6.800-6.900V6.200c0-.9.600-1.500 1.400-1.500zM16.900 9.100v4.700h1.100a2.350 2.350 0 0 0 0-4.700z\"/>","out":"<g stroke=\"#000\" stroke-width=\"2.4\" stroke-linejoin=\"round\"><path fill-rule=\"evenodd\" d=\"M3.700 4.700h11.700c.9 0 1.500.6 1.500 1.500v.8h1.200a4.400 4.400 0 0 1 0 8.800h-1.700c-1.100 2.400-3.400 4-6.200 4H9.100c-4.100 0-6.800-2.800-6.800-6.900V6.200c0-.9.600-1.500 1.400-1.500zM16.900 9.100v4.700h1.100a2.350 2.350 0 0 0 0-4.700z\"/></g>","glyph":"<path d=\"M9.60 15.66C9.08 15.66 5.30 12.82 5.30 10.24C5.30 8.78 6.38 7.74 7.62 7.74C8.48 7.74 9.21 8.22 9.60 8.95C9.99 8.22 10.72 7.74 11.58 7.74C12.82 7.74 13.90 8.78 13.90 10.24C13.90 12.82 10.12 15.66 9.60 15.66Z\"/>","core":"<g stroke=\"#000\" stroke-width=\"1.50\" stroke-linejoin=\"round\"><path fill-rule=\"evenodd\" d=\"M3.700 4.700h11.700c.9 0 1.500.6 1.500 1.500v.8h1.200a4.400 4.400 0 0 1 0 8.800h-1.700c-1.100 2.400-3.400 4-6.200 4H9.100c-4.100 0-6.800-2.800-6.800-6.900V6.200c0-.9.600-1.500 1.400-1.500zM16.900 9.100v4.700h1.100a2.350 2.350 0 0 0 0-4.700z\"/></g>"}};
var VS="#version 300 es\nin vec2 a;out vec2 q;void main(){q=a;gl_Position=vec4(a,0.,1.);}";
var FS=`#version 300 es
precision highp float;
precision highp int;  // a phone reads a plain int as 16 bits, and 0xRRGGBB below would lose its red
in vec2 q;out vec4 o;
uniform sampler2D M;   // r face, g face with rim, b drawing, a face with rim less the dark outer line
uniform bool featured;uniform float LOD;uniform int K;uniform float PX;uniform float SPAN;uniform vec2 T;
#define PI 3.14159265
vec4 at(vec2 p,float l){vec2 u=vec2(p.x,-p.y)/24.+.5;if(u.x<0.||u.y<0.||u.x>1.||u.y>1.)return vec4(0.);return textureLod(M,u,l);}
vec4 m(vec2 p){return at(p,LOD);}
vec3 h(int c){return pow(vec3(float((c>>16)&255),float((c>>8)&255),float(c&255))/255.,vec3(2.2));}
vec3 ramp(float t,vec3 a,vec3 b,vec3 c,vec3 d){t=clamp(t,0.,1.)*3.;return t<1.?mix(a,b,smoothstep(0.,1.,t)):t<2.?mix(b,c,smoothstep(0.,1.,t-1.)):mix(c,d,smoothstep(0.,1.,t-2.));}
float gs(float x,float w){return exp(-x*x/(w*w));}
/* which way an edge faces, from the softened mask: a narrow chamfer that catches the light, not a relief */
vec2 slope(vec2 p,int c,float l,float e){return vec2(at(p-vec2(e,0.),l)[c]-at(p+vec2(e,0.),l)[c],at(p-vec2(0.,e),l)[c]-at(p+vec2(0.,e),l)[c]);}
/* turned metal: light in rays round the middle, they walk when the mark leans */
float turned(vec2 p){float a=atan(p.y,p.x)-T.y*2.1+T.x*1.3,r=length(p);return mix(.55,.5+.34*cos(2.*a-1.9)+.13*cos(3.*a+.5),smoothstep(0.,3.6,r));}
vec3 gold(float t){return ramp(t,h(0x7a4a08),h(0xcf9322),h(0xffd970),h(0xfff1bd));}
vec4 shade(vec2 p){
  vec4 a=m(p);if(a.g<.002)return vec4(0.);
  vec2 lamp=normalize(vec2(-.55+T.y*1.6,.83-T.x*1.6));
  bool black=K>2;
  float fine=smoothstep(60.,130.,PX);   /* detail that only a large mark can carry */
  float l=LOD+mix(.9,1.3,fine),e=mix(.5,.26,fine);
  float edge=dot(slope(p,1,l,e),lamp),lip=dot(slope(p,2,l,e*.8),lamp);
  vec3 rim,face,ink;
  vec2 c0=K==1?vec2(0.,-1.6):K==2?vec2(-2.4,-.2):vec2(0.);
  float t=turned(p-c0),glow=gs(length(p-vec2(-4.4,5.2)-vec2(T.y,-T.x)*16.),6.);
  if(black){
    face=ramp(t*.92+.24*glow,h(0x080808),h(0x201e1c),h(0x433f3b),h(0x88827a));
    rim=gold(.52+.36*cos(2.*(atan(p.y,p.x)-T.y*2.2+T.x)-1.7)+.20*edge);
    ink=gold(.60+.032*p.y+.10*sin((p.x+p.y)*.34+T.y*5.-T.x*4.)+.16*lip);
    /* the drawing stands on the black with a thin dark line under it */
    face*=1.-.75*clamp(m(p+vec2(-.12,.42)).b-a.b,0.,1.);
  }else{
    face=ramp(t*.98-.05+.24*glow,h(0x235f96),h(0x5fa2d3),h(0xb4dcf6),h(0xf5fbff));
    rim=ramp(.26+.16*cos(2.*(atan(p.y,p.x)-T.y*2.)-1.2)+.22*edge,h(0x071f36),h(0x123f64),h(0x2f709f),h(0xa9d7f2));
    ink=mix(h(0x0a2a47),h(0x17507c),smoothstep(7.,-8.,p.y));
    /* Red enamel in the heart of every Ko-fi cup, including the small marks on device pages. */
    if(K==2)ink=mix(h(0xba0928),h(0xff394a),smoothstep(-4.,3.,p.y+T.x*3.));
    /* cut into the metal: light on the lower lip, shade under the upper one */
    face=mix(face,vec3(1.),.8*clamp(m(p+vec2(0.,.42)).b-a.b,0.,1.));
    ink*=1.-.45*clamp(1.-m(p+vec2(0.,.55)).b,0.,1.);
    if(featured){
      /* The home support button shows the bevel, the tool marks and the narrow reflection of a softbox. */
      vec2 d=p-c0;
      float radius=length(d);
      float grain=sin(radius*49.)*.018+sin(radius*31.)*.012;
      float shine=gs(d.x+.42*d.y-18.*T.y+9.*T.x-3.,1.45);
      face=mix(face*(1.+grain),vec3(1.),.26*shine);
      float bevel=dot(slope(p,0,l,.19),lamp);
      rim=mix(rim,h(0xbde9ff),clamp(.65*edge-.44*bevel+.2*shine,0.,1.));
      ink=mix(ink,h(0xffb3a5),.30*shine+.18*max(lip,0.));
    }
  }
  /* a groove between the rim and the face, and a dark outer line, so the mark stays sharp on paper */
  float groove=clamp((1.-a.r)*at(p,max(LOD+.7,2.)).r*2.,0.,1.);
  rim*=1.-(black?.72:.55)*groove*mix(.6,1.,fine);
  rim=mix(rim,black?h(0x3a2203):h(0x06192b),.85*(1.-a.a));
  vec3 c=mix(face,ink,a.b);
  return vec4(mix(rim,c,a.r),a.g);
}
void main(){
  float u=SPAN*2./PX;int n=PX<160.?4:2;vec4 s=vec4(0.);
  for(int y=0;y<n;y++)for(int x=0;x<n;x++){vec2 p=q*SPAN+(vec2(float(x),float(y))+.5-float(n)*.5)/float(n)*u;vec4 v=shade(p);s+=vec4(pow(clamp(v.rgb,0.,1.),vec3(1./2.2))*v.a,v.a);}
  o=s/float(n*n);
}`;
var GL=null,glc=null,U={},TX=[],KI={community:0,sent:1,backed:2,full:3,bluetooth:4},OVER=1.12,bad=false,ready=false,onready=[],gen=0;
function init(){
  if(GL||bad)return !!GL;
  glc=document.createElement("canvas");
  GL=glc.getContext("webgl2",{alpha:true,premultipliedAlpha:true,antialias:false,preserveDrawingBuffer:true,powerPreference:"low-power"});
  if(!GL){bad=true;return false;}
  /* a browser may drop the context (driver reset, a tab in the background): the pictures return at once, the drawing when the context does */
  glc.addEventListener("webglcontextlost",function(e){e.preventDefault();ready=false;gen++;stop();L.forEach(off);});
  glc.addEventListener("webglcontextrestored",function(){if(setup())load();});
  if(setup())load();
  return !!GL;
}
/* work that may wait for a moment without scrolling or input */
function quiet(f){window.requestIdleCallback?requestIdleCallback(f,{timeout:1500}):setTimeout(f,60);}
function setup(){
  function sh(t,s){var x=GL.createShader(t);GL.shaderSource(x,s);GL.compileShader(x);if(!GL.getShaderParameter(x,GL.COMPILE_STATUS))throw new Error(GL.getShaderInfoLog(x));return x;}
  try{
    var p=GL.createProgram();GL.attachShader(p,sh(GL.VERTEX_SHADER,VS));GL.attachShader(p,sh(GL.FRAGMENT_SHADER,FS));GL.linkProgram(p);
    if(!GL.getProgramParameter(p,GL.LINK_STATUS))throw new Error(GL.getProgramInfoLog(p));
    GL.useProgram(p);var b=GL.createBuffer();GL.bindBuffer(GL.ARRAY_BUFFER,b);GL.bufferData(GL.ARRAY_BUFFER,new Float32Array([-1,-1,3,-1,-1,3]),GL.STATIC_DRAW);
    var l=GL.getAttribLocation(p,"a");GL.enableVertexAttribArray(l);GL.vertexAttribPointer(l,2,GL.FLOAT,false,0,0);
    ["featured","LOD","M","K","PX","SPAN","T"].forEach(function(n){U[n]=GL.getUniformLocation(p,n);});
    return true;
  }catch(e){if(GL.isContextLost())return false;console.error("marks:",e.message);GL=null;bad=true;return false;}
}
/* the drawings (SVG, the same ones as the picture under the canvas) become masks, one kind per task, so that no task is long */
function load(){
  var ks=Object.keys(KI),N=512,g=gen;TX=[];
  (function next(i){
    if(i===ks.length){ready=true;onready.splice(0).forEach(function(f){f();});wake();return;}
    var im=[],left=4;
    ["shape","out","glyph","core"].forEach(function(n,j){var x=new Image();x.onload=function(){im[j]=x;if(!--left)quiet(function(){if(g===gen&&up(i,im))next(i+1);});};
      x.src="data:image/svg+xml,"+encodeURIComponent("<svg xmlns='http://www.w3.org/2000/svg' width='"+N+"' height='"+N+"' viewBox='0 0 24 24'>"+ART[ks[i]][n]+"</svg>");});
  })(0);
  /* protection against fingerprinting returns noise or one colour instead of the drawing: empty corners and a full middle tell them apart */
  function whole(s){function a(x,y){return s[(y*N+x)*4+3];}var e=N-1,h=N>>1;return a(0,0)<8&&a(e,0)<8&&a(0,e)<8&&a(e,e)<8&&a(h,h)>200;}
  function up(i,im){
    var d=new Uint8Array(N*N*4);
    try{
      for(var j=0;j<4;j++){var c=document.createElement("canvas");c.width=c.height=N;var x=c.getContext("2d",{willReadFrequently:true});x.drawImage(im[j],0,0,N,N);var s=x.getImageData(0,0,N,N).data;
        if(j<2&&!whole(s))throw 0;
        for(var t=0;t<N*N;t++)d[t*4+j]=s[t*4+3];}
    }catch(e){GL=null;bad=true;return false;}   /* the pictures stay */
    TX[i]=GL.createTexture();GL.bindTexture(GL.TEXTURE_2D,TX[i]);GL.texImage2D(GL.TEXTURE_2D,0,GL.RGBA8,N,N,0,GL.RGBA,GL.UNSIGNED_BYTE,d);GL.generateMipmap(GL.TEXTURE_2D);
    GL.texParameteri(GL.TEXTURE_2D,GL.TEXTURE_MIN_FILTER,GL.LINEAR_MIPMAP_LINEAR);GL.texParameteri(GL.TEXTURE_2D,GL.TEXTURE_MAG_FILTER,GL.LINEAR);GL.texParameteri(GL.TEXTURE_2D,GL.TEXTURE_WRAP_S,GL.CLAMP_TO_EDGE);GL.texParameteri(GL.TEXTURE_2D,GL.TEXTURE_WRAP_T,GL.CLAMP_TO_EDGE);
    return true;
  }
}
function draw(cv,kind,px,tx,ty,featured){
  if(!init()||!ready||GL.isContextLost())return false;
  if(glc.width<px||glc.height<px){glc.width=Math.max(glc.width,px);glc.height=Math.max(glc.height,px);}
  GL.viewport(0,0,px,px);GL.scissor(0,0,px,px);GL.enable(GL.SCISSOR_TEST);GL.clearColor(0,0,0,0);GL.clear(GL.COLOR_BUFFER_BIT);
  GL.bindTexture(GL.TEXTURE_2D,TX[KI[kind]]);
  GL.uniform1i(U.featured,featured?1:0);
  GL.uniform1i(U.M,0);GL.uniform1f(U.LOD,Math.max(0,Math.log2(512*OVER/px)-.9-(px<160?1:0)));GL.uniform1i(U.K,KI[kind]);GL.uniform1f(U.PX,px);GL.uniform1f(U.SPAN,12*OVER);GL.uniform2f(U.T,tx,ty);
  GL.drawArrays(GL.TRIANGLES,0,3);
  if(cv.width!==px){cv.width=cv.height=px;}
  var c=cv.getContext("2d");c.clearRect(0,0,px,px);c.drawImage(glc,0,glc.height-px,px,px,0,0,px,px);
  return true;
}

/* ---- life: every .dmk leans to the pointer, the tilt of the phone and the scroll; it spins like a coin when its card opens or when it is pressed ---- */
var motion=window.matchMedia&&matchMedia("(prefers-reduced-motion: reduce)"),mouse=window.matchMedia&&matchMedia("(hover:hover)");
var L=[],raf=0,hold=0,last=0,scrolled=0,still=motion&&motion.matches;
/* at rest one light passes over the whole list, corner to corner, every REST seconds; between two passes nothing is drawn */
var REST=11;
function phase(m,t){return((t/1000-m.late)%REST+REST)%REST;}
function place(m,r){m.late=r.left/1300+(r.top+window.scrollY)/620;}
var P={x:0,y:0,on:false},O={x:0,y:0,bx:null,by:null,on:false},io=null,ro=null;
function clamp(v,a){return v<-a?-a:v>a?a:v;}
function any(){for(var i=0;i<L.length;i++)if(L[i].vis)return true;return false;}
/* about 60 frames a second on every screen; with a mouse nothing is drawn while the page scrolls and for 140 ms after. A timer waits, not empty frames */
function kick(){
  if(still||raf||hold||!ready)return;
  var n=performance.now(),w=Math.max(last?last+13-n:0,scrolled?scrolled+140-n:0);
  if(w>2)hold=setTimeout(function(){hold=0;kick();},w-1);else raf=requestAnimationFrame(tick);
}
function stop(){cancelAnimationFrame(raf);clearTimeout(hold);clearTimeout(napT);raf=hold=0;}
function wake(){L.forEach(function(m){m.dirty=1;if(still&&m.vis)paint(m,-.04,.05);});if(any())kick();}
function off(m){m.on=0;m.el.classList.remove("live");m.cv.width=m.cv.height=0;m.cv.style.transform="";}
function paint(m,tx,ty){
  var s=m.s||(m.s=m.el.offsetWidth);if(!s)return false;
  var px=Math.min(900,Math.ceil(s*OVER*Math.min(3,Math.max(m.featured?1.5:1,window.devicePixelRatio||1))-1e-6));
  var f=ty%(2*Math.PI);if(f>Math.PI)f-=2*Math.PI;if(f<-Math.PI)f+=2*Math.PI;if(f>Math.PI/2)f-=Math.PI;if(f<-Math.PI/2)f+=Math.PI;
  if(!draw(m.cv,m.kind,px,tx,clamp(f,1.15),m.featured))return false;
  /* flat at rest: a resting mark keeps no 3D layer */
  m.cv.style.transform=Math.abs(tx)+Math.abs(ty)<.01?"":"perspective("+(s*5)+"px) rotateX("+(-tx).toFixed(4)+"rad) rotateY("+ty.toFixed(4)+"rad)";
  if(!m.on){m.on=1;m.el.classList.add("live");}
  return true;
}
function tick(t){
  raf=0;if(still||!ready)return;
  var dt=Math.min(.034,(t-last)/1000||.016),busy=false,i,m;last=t;
  if(P.on)for(i=0;i<L.length;i++)if(L[i].vis)L[i].r=L[i].target.getBoundingClientRect();   /* every read before the first write */
  for(i=0;i<L.length;i++){m=L[i];if(!m.vis)continue;
    var tx=0,ty=0,r=m.r;
    if(P.on){var dx=P.x-(r.left+r.width/2),dy=P.y-(r.top+r.height/2),R=m.featured?r.width*.57:Math.max(150,r.width*2.2),k=Math.exp(-(dx*dx+dy*dy)/(R*R*9));
      if(k<.05)k=0;   /* far marks ignore the pointer */
      ty+=clamp(dx/R,1)*.42*k;tx-=clamp(dy/(m.featured?r.height:R),1)*.42*k;}
    if(O.on){ty+=O.x;tx+=O.y;}
    /* the slow lean that carries the light */
    var ph=phase(m,t);if(ph<2.6&&!(m.featured&&P.on)){var w=Math.sin(ph/2.6*Math.PI);ty+=Math.sin(ph/2.6*2*Math.PI)*.30*w;tx-=w*w*.17;busy=true;}
    ty+=m.turn;
    m.vx+=((tx-m.x)*110-m.vx*13)*dt;m.vy+=((ty-m.y)*(Math.abs(ty-m.y)>.7?34:110)-m.vy*(Math.abs(ty-m.y)>.7?7:13))*dt;
    m.x+=m.vx*dt;m.y+=m.vy*dt;
    if(Math.abs(m.y-m.turn)<.02&&Math.abs(m.turn)>6){m.turn=0;m.y=m.y%(2*Math.PI);if(m.y>Math.PI)m.y-=2*Math.PI;if(m.y<-Math.PI)m.y+=2*Math.PI;}
    if(Math.abs(m.x-m.px)+Math.abs(m.y-m.py)>.0012||!m.on||m.dirty){if(paint(m,m.x,m.y)){m.px=m.x;m.py=m.y;m.dirty=0;}}
    if(Math.abs(m.vx)+Math.abs(m.vy)+Math.abs(tx-m.x)+Math.abs(ty-m.y)>.004)busy=true;}
  if(busy)kick();else nap();
}
var napT=0;
function nap(){clearTimeout(napT);if(still||!any())return;var d=REST*1000,t=performance.now();L.forEach(function(m){if(m.vis)d=Math.min(d,(REST-phase(m,t))*1000);});napT=setTimeout(kick,Math.max(30,d));}
function add(el){
  if(el._dm||!ready)return;el._dm=1;
  var cv=document.createElement("canvas");cv.className="dmk-c";cv.setAttribute("aria-hidden","true");el.appendChild(cv);
  var m={el:el,cv:cv,featured:el.hasAttribute("data-featured"),kind:el.getAttribute("data-k"),x:0,y:0,vx:0,vy:0,px:9,py:9,turn:0,late:0,vis:false,on:0,s:0};
  /* Follow the pointer across the whole support button, including its label. */
  m.target=m.featured ? el.closest("a")||el : el;
  el._m=m;L.push(m);
  if(io)io.observe(el);else m.vis=true;
  if(ro)ro.observe(el);
}
function scan(root){[].forEach.call((root||document).querySelectorAll(".dmk"),add);}
function spin(el,n){var m=el._m;if(!m||still)return;m.turn+=(n||1)*2*Math.PI;kick();}
/* a coin landing: starts turned away and settles */
function land(el,i){var m=el._m;if(!m||still)return;m.s=el.offsetWidth;m.y=-2*Math.PI+.2;m.x=.25;m.vy=0;m.turn=0;m.px=9;m.vis=true;kick();}
function start(){
  if(!init())return;
  if(!ready){onready.push(start);return;}
  if("IntersectionObserver" in window)io=new IntersectionObserver(function(es){es.forEach(function(e){var m=e.target._m;if(!m)return;m.vis=e.isIntersecting;if(m.vis){place(m,e.boundingClientRect);if(still)paint(m,-.04,.05);else kick();}});},{rootMargin:"40px"});
  if(window.ResizeObserver)ro=new ResizeObserver(function(es){es.forEach(function(e){var m=e.target._m;m.s=e.target.offsetWidth;m.dirty=1;});es.forEach(function(e){var m=e.target._m;if(still&&m.vis)paint(m,-.04,.05);});if(any())kick();});
  scan();
  function applyMotion(){
    still=motion.matches;
    stop();last=0;
    P.on=O.on=false;O.bx=O.by=null;
    L.forEach(function(m){
      m.x=m.y=m.vx=m.vy=m.turn=0;m.dirty=1;
      if(still&&m.vis)paint(m,-.04,.05);
    });
    if(!still)kick();
  }
  if(motion){
    if(motion.addEventListener)motion.addEventListener("change",applyMotion);
    else if(motion.addListener)motion.addListener(applyMotion);
    if(still||motion.matches)applyMotion();
  }
  addEventListener("pointermove",function(e){if(!still&&e.pointerType==="mouse"){P.x=e.clientX;P.y=e.clientY;P.on=true;if(any())kick();}},{passive:true});
  document.addEventListener("pointerleave",function(){P.on=false;if(any())kick();});
  var sy=window.scrollY;
  addEventListener("scroll",function(){
    var d=window.scrollY-sy;sy=window.scrollY;if(still)return;
    if(!mouse||mouse.matches){scrolled=performance.now();return;}
    if(!any())return;
    L.forEach(function(m){if(m.vis){m.vx+=clamp(d*.035,1.6);m.vy+=clamp(d*.022,1.1);}});kick();},{passive:true});
  addEventListener("deviceorientation",function(e){
    if(still||e.gamma==null||e.beta==null)return;
    if(O.bx==null){O.bx=e.gamma;O.by=e.beta;}
    /* the way the phone is held is the rest position, and it follows slowly */
    O.bx+=(e.gamma-O.bx)*.006;O.by+=(e.beta-O.by)*.006;
    if(!any())return;
    var x=clamp((e.gamma-O.bx)/26,.62),y=clamp((e.beta-O.by)/30,.46);
    if(!O.on||Math.abs(x-O.x)+Math.abs(y-O.y)>.004){O.x=x;O.y=y;O.on=true;kick();}
  },{passive:true});
  addEventListener("click",function(e){var el=e.target.closest&&e.target.closest(".dmk");if(el&&(el.closest(".mcard")||el.hasAttribute("data-spin")))spin(el,1);},true);
  document.addEventListener("visibilitychange",function(){if(!document.hidden){last=0;if(any())kick();}});
}
/* prepared in a quiet moment after the page has loaded, or when the first mark comes near the window; until then the pictures are there */
function near(){
  if(!document.querySelector(".dmk"))return;
  if(!("IntersectionObserver" in window)){start();return;}
  var begun=false,begin=function(){if(begun)return;begun=true;o.disconnect();start();},later=function(){setTimeout(function(){quiet(begin);},900);};
  var o=new IntersectionObserver(function(es){if(es.some(function(e){return e.isIntersecting;}))quiet(begin);},{rootMargin:"600px 0px"});
  [].forEach.call(document.querySelectorAll(".dmk"),function(el){o.observe(el);});
  if(document.readyState==="complete")later();else addEventListener("load",later,{once:true});
}
window.__dacMarks={scan:scan,spin:spin,land:land,list:L};
if(document.readyState==="loading")document.addEventListener("DOMContentLoaded",near);else near();
})();
