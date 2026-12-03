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
	"encoding/json"
	"fmt"
	"io"

	"github.com/anishathalye/porcupine"
)

// Model adapters own application payloads; the common history code owns observation semantics.
type modelAdapter struct {
	Model        porcupine.Model
	DecodeInput  func(string, json.RawMessage) (interface{}, error)
	DecodeOutput func(json.RawMessage) (interface{}, error)
}

var modelRegistry = map[string]func(json.RawMessage) (modelAdapter, error){
	"counter":  counterAdapter,
	"register": registerAdapter,
}

type ModelInput struct {
	Function string
	Value    interface{}
}

type ModelOutput struct {
	Outcome string
	Value   interface{}
}

func decodeJSON(data json.RawMessage, target interface{}) error {
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(target); err != nil {
		return err
	}
	if err := decoder.Decode(new(interface{})); err != io.EOF {
		return fmt.Errorf("expected exactly one JSON value")
	}
	return nil
}

func describeOperation(input, output interface{}) string {
	in, out := input.(ModelInput), output.(ModelOutput)
	request, _ := json.Marshal(in.Value)
	response, _ := json.Marshal(out.Value)
	return fmt.Sprintf("%s(%s) → %s %s", in.Function, request, out.Outcome, response)
}
