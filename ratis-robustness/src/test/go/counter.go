// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//	http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"math"

	"github.com/anishathalye/porcupine"
)

func counterAdapter(initial json.RawMessage) (modelAdapter, error) {
	var value *int64
	if err := decodeJSON(initial, &value); err != nil {
		return modelAdapter{}, err
	}
	if value == nil || *value != 0 {
		return modelAdapter{}, fmt.Errorf("counter initial state must be zero")
	}
	return modelAdapter{
		Model: counterModel(*value),
		DecodeInput: func(function string, data json.RawMessage) (interface{}, error) {
			if (function != "increment" && function != "query") || !bytes.Equal(bytes.TrimSpace(data), []byte("null")) {
				return nil, fmt.Errorf("counter requires increment/query with null input")
			}
			return nil, nil
		},
		DecodeOutput: func(data json.RawMessage) (interface{}, error) {
			var value *int64
			if err := decodeJSON(data, &value); err != nil {
				return nil, err
			}
			if value == nil || *value < 0 {
				return nil, fmt.Errorf("counter output requires a nonnegative integer")
			}
			return *value, nil
		},
	}, nil
}

func counterModel(initial int64) porcupine.Model {
	model := porcupine.NondeterministicModel{
		Init: func() []interface{} { return []interface{}{initial} },
		StepContext: func(ctx context.Context, state, input, output interface{}) []interface{} {
			if ctx.Err() != nil {
				return nil
			}
			n, in, out := state.(int64), input.(ModelInput), output.(ModelOutput)
			function := in.Function
			if out.Outcome == "fail" || (out.Outcome == "unknown" && function == "query") {
				return []interface{}{n}
			}
			if out.Outcome == "unknown" {
				if n == math.MaxInt64 {
					return []interface{}{n}
				}
				return []interface{}{n, n + 1}
			}
			if function == "query" && out.Value.(int64) == n {
				return []interface{}{n}
			}
			if function == "increment" && n < math.MaxInt64 && out.Value.(int64) == n+1 {
				return []interface{}{n + 1}
			}
			return nil
		},
		Equal:                     func(a, b interface{}) bool { return a.(int64) == b.(int64) },
		Hash:                      func(state interface{}) uint64 { return uint64(state.(int64)) },
		DescribeOperation:         describeOperation,
		DescribeState:             func(state interface{}) string { return fmt.Sprint(state) },
		DescribeOperationMetadata: describeOperationMetadata,
	}
	return model.ToModel()
}
