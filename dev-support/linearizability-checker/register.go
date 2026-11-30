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
	"context"
	"encoding/json"
	"fmt"
	"github.com/anishathalye/porcupine"
	"math"
	"sort"
)

type RegisterInput struct {
	Key     string  `json:"key"`
	Value   *string `json:"value,omitempty"`
	Version *int64  `json:"version,omitempty"`
}

type RegisterOutput struct {
	Value   *string `json:"value"`
	Version *int64  `json:"version"`
	Success *bool   `json:"success"`
}

type registerState struct {
	Value   string
	Version int64
}

func (op Operation) validate(model string) error {
	if op.Outcome != "ok" && op.Outcome != "fail" && op.Outcome != "unknown" {
		return fmt.Errorf("unknown outcome %q", op.Outcome)
	}
	if model == "counter" {
		if op.Input != nil || op.Output != nil || (op.Function != "increment" && op.Function != "query") {
			return fmt.Errorf("unexpected counter operation")
		}
		if (op.Outcome == "ok") != (op.Value != nil) || (op.Value != nil && *op.Value < 0) {
			return fmt.Errorf("only successful counter operations require a nonnegative value")
		}
		return nil
	}
	in := op.Input
	if in == nil || in.Key == "" || op.Value != nil {
		return fmt.Errorf("register input requires a key")
	}
	switch op.Function {
	case "get":
		if in.Value != nil || in.Version != nil {
			return fmt.Errorf("get has no value or precondition")
		}
	case "put":
		if in.Value == nil || in.Version != nil {
			return fmt.Errorf("put requires a value and no precondition")
		}
	case "cas":
		if in.Value == nil || in.Version == nil || *in.Version < 0 {
			return fmt.Errorf("cas requires a value and nonnegative version")
		}
	default:
		return fmt.Errorf("unknown register function %q", op.Function)
	}
	if (op.Outcome == "ok") != (op.Output != nil) {
		return fmt.Errorf("only successful operations require an output")
	}
	if out := op.Output; out != nil && (out.Value == nil || out.Version == nil || *out.Version < 0 || out.Success == nil) {
		return fmt.Errorf("output requires value, nonnegative version and success")
	}
	return nil
}

func registerModel() porcupine.Model {
	model := porcupine.NondeterministicModel{
		Partition: func(history []porcupine.Operation) [][]porcupine.Operation {
			byKey := make(map[string][]porcupine.Operation)
			for _, op := range history {
				key := op.Input.(RegisterInput).Key
				byKey[key] = append(byKey[key], op)
			}
			keys := make([]string, 0, len(byKey))
			for key := range byKey {
				keys = append(keys, key)
			}
			sort.Strings(keys)
			parts := make([][]porcupine.Operation, 0, len(keys))
			for _, key := range keys {
				parts = append(parts, byKey[key])
			}
			return parts
		},
		Init: func() []interface{} { return []interface{}{registerState{}} },
		StepContext: func(ctx context.Context, state, input, output interface{}) []interface{} {
			if ctx.Err() != nil {
				return nil
			}
			current, in, op := state.(registerState), input.(RegisterInput), output.(Operation)
			next, success := current, true
			switch op.Function {
			case "put", "cas":
				success = op.Function == "put" || *in.Version == current.Version
				if success {
					if current.Version == math.MaxInt64 {
						return nil
					}
					next = registerState{*in.Value, current.Version + 1}
				}
			}
			if op.Outcome == "fail" {
				return []interface{}{current}
			}
			if op.Outcome == "unknown" {
				if next == current {
					return []interface{}{current}
				}
				return []interface{}{current, next}
			}
			out := op.Output
			if *out.Success != success || *out.Value != next.Value || *out.Version != next.Version {
				return nil
			}
			return []interface{}{next}
		},
		Equal: func(a, b interface{}) bool { return a.(registerState) == b.(registerState) },
		Hash: func(state interface{}) uint64 {
			s := state.(registerState)
			h := uint64(s.Version)
			for _, c := range s.Value {
				h = h*131 + uint64(c)
			}
			return h
		},
		DescribeState: func(state interface{}) string {
			s := state.(registerState)
			return fmt.Sprintf("%q @ %d", s.Value, s.Version)
		},
		DescribeOperation: func(input, output interface{}) string {
			in, op := input.(RegisterInput), output.(Operation)
			request, _ := json.Marshal(in)
			response, _ := json.Marshal(op.Output)
			return fmt.Sprintf("%s(%s) → %s %s", op.Function, request, op.Outcome, response)
		},
		DescribeOperationMetadata: describeOperationMetadata,
	}
	return model.ToModel()
}
